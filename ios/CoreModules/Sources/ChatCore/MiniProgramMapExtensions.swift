import CoreGraphics
import Foundation
import ImageIO

/// A path is completely validated before the first marker is touched. Each
/// frame starts at the previous endpoint (including rotations with no move).
struct MiniProgramMarkerMotion {
    typealias Params = [String: Any]
    private struct Step {
        let from: MiniProgramMapPoint
        let to: MiniProgramMapPoint
        let rotation: Double
        let delta: Double
        let start: Double
        let end: Double
    }
    private let steps: [Step]
    let original: MiniProgramMapMarker
    let duration: Double
    static func wrap(_ degrees: Double) -> Double {
        let value = degrees.truncatingRemainder(dividingBy: 360)
        return value > 180 ? value - 360 : (value < -180 ? value + 360 : value)
    }

    init?(event: String, params: Params, map: MiniProgramMapState) {
        guard let id = MiniProgramMapOperations.key(params["markerId"]),
            let marker = map.markers.first(where: { $0.id == id }),
            var point = MiniProgramMapPoint(marker.latitude, marker.longitude)
        else { return nil }
        original = marker
        var rotation = marker.rotation
        var elapsed: Double = 0
        var path = [Step]()
        func append(_ next: MiniProgramMapPoint, _ delta: Double, _ time: Double) {
            let end = elapsed + time / 1000
            path.append(Step(from: point, to: next, rotation: rotation, delta: delta, start: elapsed, end: end))
            elapsed = end
            point = next
            rotation += delta
        }
        if event == "moveMapMarkerAlong" {
            guard let input = params["path"] as? [Params], (1...2000).contains(input.count),
                let milliseconds = MiniProgramMapOperations.number(params["duration"]),
                (0...120_000).contains(milliseconds)
            else { return nil }
            let rotate = params["autoRotate"] as? Bool ?? true
            var distance: Double = 0
            var segments = [(MiniProgramMapPoint, Double, Double)]()
            var last = point
            for entry in input {
                guard let p = MiniProgramMapPoint(entry) else { return nil }
                let dx = Self.wrap(p.longitude - last.longitude) * cos((last.latitude + p.latitude) * .pi / 360)
                let dy = p.latitude - last.latitude
                let length = hypot(dx, dy)
                if length > 0 {
                    distance += length
                    segments.append((p, length, atan2(dx, dy) * 180 / .pi))
                }
                last = p
            }
            if segments.isEmpty { append(last, 0, 0) }
            for (p, length, angle) in segments {
                if rotate { rotation += Self.wrap(angle - rotation) }
                append(p, 0, milliseconds * length / distance)
            }
        } else if event == "translateMapMarker" {
            let frames: [Params]
            if let input = params["keyFrames"] {
                guard let batch = input as? [Params], (1...64).contains(batch.count) else { return nil }
                frames = batch
            } else if var destination = params["destination"] as? Params {
                destination["duration"] = params["duration"]
                destination["rotate"] = params["rotate"]
                frames = [destination]
            } else {
                return nil
            }
            for frame in frames {
                let moving = frame["latitude"] != nil || frame["longitude"] != nil
                guard moving || frame["rotate"] != nil,
                    let next = moving ? MiniProgramMapPoint(frame) : point,
                    let delta = MiniProgramMapOperations.number(frame["rotate"] ?? 0), abs(delta) <= 3600,
                    let time = MiniProgramMapOperations.number(frame["duration"] ?? 0), (0...120_000).contains(time)
                else { return nil }
                append(next, delta, time)
            }
        } else {
            return nil
        }
        guard !path.isEmpty, elapsed <= 120.0001 else { return nil }
        duration = elapsed
        steps = path
    }

    func marker(at time: TimeInterval) -> MiniProgramMapMarker {
        var value = original
        if let frame = steps.first(where: { time < $0.end }) ?? steps.last {
            let unit = frame.end > frame.start ? min(1, max(0, (time - frame.start) / (frame.end - frame.start))) : 1
            value.latitude =
                unit == 1 ? frame.to.latitude : frame.from.latitude + unit * (frame.to.latitude - frame.from.latitude)
            value.longitude =
                unit == 1
                ? frame.to.longitude
                : Self.wrap(frame.from.longitude + unit * Self.wrap(frame.to.longitude - frame.from.longitude))
            value.rotation = frame.rotation + unit * frame.delta
        }
        value.animation = nil
        return value
    }
}

struct MiniProgramMapBounds: Equatable, Sendable {
    let southwest: MiniProgramMapPoint
    let northeast: MiniProgramMapPoint
    init?(_ input: [String: Any]) {
        guard let sw = input["southwest"] as? [String: Any], let ne = input["northeast"] as? [String: Any],
            let a = MiniProgramMapPoint(sw), let b = MiniProgramMapPoint(ne),
            a.latitude < b.latitude, a.longitude < b.longitude
        else { return nil }
        southwest = a
        northeast = b
    }
}

struct MiniProgramMapControl: Identifiable, Equatable, Sendable {
    let id: String
    let numeric: Bool
    let icon: String
    let position: CGRect
    let clickable: Bool
    var identifier: Any {
        if numeric, let value = Int(id) { return value }
        return id
    }

    init?(_ item: [String: Any], ordinal: Int) {
        let raw = item["id"] ?? ordinal
        guard let key = MiniProgramMapOperations.key(raw),
            let icon = item["iconPath"] as? String, !icon.isEmpty, icon.utf8.count <= 4096,
            let frame = item["position"] as? [String: Any],
            let x = MiniProgramMapOperations.number(frame["left"]), abs(x) <= 8192,
            let y = MiniProgramMapOperations.number(frame["top"]), abs(y) <= 8192,
            let w = MiniProgramMapOperations.number(frame["width"]), (1...1024).contains(w),
            let h = MiniProgramMapOperations.number(frame["height"]), (1...1024).contains(h)
        else { return nil }
        self.id = key
        self.numeric = raw is Int
        self.position = CGRect(x: x, y: y, width: w, height: h)
        self.icon = icon
        clickable = item["clickable"] as? Bool ?? false
    }
}

struct MiniProgramMapGround: Identifiable, Equatable, Sendable {
    let id: String
    let bounds: MiniProgramMapBounds
    let icon: String
    let opacity: Double
    let z: Double
    let visible: Bool

    init?(_ input: [String: Any]) {
        guard let id = MiniProgramMapOperations.key(input["id"]), let b = input["bounds"] as? [String: Any],
            let bounds = MiniProgramMapBounds(b),
            let src = input["src"] as? String, !src.isEmpty, src.utf8.count <= 4096,
            let opacity = MiniProgramMapOperations.number(input["opacity"] ?? 1), (0...1).contains(opacity),
            let z = MiniProgramMapOperations.number(input["zIndex"] ?? 1), abs(z) <= 100_000
        else { return nil }
        self.id = id
        self.bounds = bounds
        icon = src
        self.opacity = opacity
        self.z = z
        visible = input["visible"] as? Bool ?? true
    }
}

struct MiniProgramMapImage: Equatable, @unchecked Sendable {
    let cg: CGImage
    static func == (a: Self, b: Self) -> Bool { a.cg === b.cg }
    var cost: Int { cg.bytesPerRow * cg.height }

    init?(data: Data, large: Bool) {
        guard data.count <= (large ? 5 : 1) * 1024 * 1024, MiniProgramImageCodec.mime(data) != nil,
            let source = CGImageSourceCreateWithData(data as CFData, nil),
            let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
            let w = properties[kCGImagePropertyPixelWidth] as? Int,
            let h = properties[kCGImagePropertyPixelHeight] as? Int,
            (1...8192).contains(w), (1...8192).contains(h), w * h <= 24_000_000
        else { return nil }
        let opts: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true, kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: large ? 1024 : 256,
        ]
        guard let image = CGImageSourceCreateThumbnailAtIndex(source, 0, opts as CFDictionary) else { return nil }
        cg = image
    }
}

extension MiniProgramMapOperations {
    static func number(_ raw: Any?) -> Double? {
        guard let n = raw as? NSNumber, CFGetTypeID(n) != CFBooleanGetTypeID(), n.doubleValue.isFinite else {
            return nil
        }
        return n.doubleValue
    }

    static func key(_ raw: Any?) -> String? {
        guard let raw, raw is String || (raw is Int && number(raw) != nil) else { return nil }
        let id = "\(raw)"
        return id.isEmpty || id.utf8.count > 128 ? nil : id
    }

    static func arc(_ p: Params) -> MiniProgramMapShape? {
        guard let id = key(p["id"]), let start = p["start"] as? Params, let end = p["end"] as? Params,
            let a = MiniProgramMapPoint(start), let b = MiniProgramMapPoint(end),
            let width = number(p["width"] ?? 2), (0...128).contains(width),
            let coefficient = number(p["angle"] ?? 30), abs(coefficient) < 180
        else { return nil }
        let dx = MiniProgramMarkerMotion.wrap(b.longitude - a.longitude)
        let dy = b.latitude - a.latitude
        guard dx != 0 || dy != 0 else { return nil }
        var cx = dx / 2 - dy * tan(coefficient * .pi / 360) / 2
        var cy = dy / 2 + dx * tan(coefficient * .pi / 360) / 2
        if let pass = p["pass"] ?? p["passPoint"] {
            guard let data = pass as? Params, let mid = MiniProgramMapPoint(data) else { return nil }
            cx = 2 * MiniProgramMarkerMotion.wrap(mid.longitude - a.longitude) - dx / 2
            cy = 2 * (mid.latitude - a.latitude) - dy / 2
        }
        var points = [MiniProgramMapPoint]()
        for i in 0...48 {
            let t = Double(i) / 48
            guard
                let point = MiniProgramMapPoint(
                    a.latitude + 2 * t * (1 - t) * cy + t * t * dy,
                    MiniProgramMarkerMotion.wrap(a.longitude + 2 * t * (1 - t) * cx + t * t * dx))
            else { return nil }
            points.append(point)
        }
        return .init(
            id: id, points: points, radius: 0, stroke: p["color"] as? String ?? "#000000FF",
            fill: "#00000000", width: width, dotted: p["dottedLine"] as? Bool ?? false)
    }
}

@MainActor
final class MiniProgramMapProjection: Equatable {
    nonisolated static func == (a: MiniProgramMapProjection, b: MiniProgramMapProjection) -> Bool { a === b }
    nonisolated init() {}
    var screen: ((MiniProgramMapPoint) -> CGPoint?)?
    var coordinate: ((CGPoint) -> MiniProgramMapPoint?)?
    func clear() {
        screen = nil
        coordinate = nil
    }
}

struct MiniProgramMapClusterOptions: Equatable, Sendable {
    var grid: Double
    var zoom: Bool
    var defaultStyle: Bool
}

struct MiniProgramMapCluster: Identifiable, Equatable, Sendable {
    var id: Int
    var ids: [String]
    var center: MiniProgramMapPoint
    var sw: MiniProgramMapPoint
    var ne: MiniProgramMapPoint

    func payload(_ map: MiniProgramMapState) -> [String: Any] {
        let members = Set(ids)
        return [
            "clusterId": id, "markerIds": map.markers.filter { members.contains($0.id) }.map(\.identifier),
            "center": center.payload, "bounds": ["southwest": sw.payload, "northeast": ne.payload],
        ]
    }

    static func groups(_ map: MiniProgramMapState, project: (MiniProgramMapPoint) -> CGPoint?) -> [Self] {
        guard let options = map.clusterOptions else { return [] }
        var buckets = [Int: [MiniProgramMapMarker]]()
        for marker in map.markers where marker.joinCluster {
            guard let point = MiniProgramMapPoint(marker.latitude, marker.longitude),
                let pos = project(point), pos.x >= 0, pos.y >= 0, pos.x < map.frame.width, pos.y < map.frame.height
            else { continue }
            let cell = Int(pos.x / options.grid) + 10000 * Int(pos.y / options.grid)
            buckets[cell, default: []].append(marker)
        }
        var results = [Self]()
        for (id, members) in buckets.sorted(by: { $0.key < $1.key }) where members.count > 1 {
            guard let first = members.first else { continue }
            var lat = 0.0
            var lon = 0.0
            var west = 0.0
            var east = 0.0
            var north = -90.0
            var south = 90.0
            for member in members {
                let dx = MiniProgramMarkerMotion.wrap(member.longitude - first.longitude)
                north = max(north, member.latitude)
                south = min(south, member.latitude)
                west = min(west, dx)
                east = max(east, dx)
                lat += member.latitude
                lon += dx
            }
            let count = Double(members.count)
            guard
                let center = MiniProgramMapPoint(
                    lat / count, MiniProgramMarkerMotion.wrap(first.longitude + lon / count)),
                let sw = MiniProgramMapPoint(south, MiniProgramMarkerMotion.wrap(first.longitude + west)),
                let ne = MiniProgramMapPoint(north, MiniProgramMarkerMotion.wrap(first.longitude + east))
            else { continue }
            results.append(Self(id: id + 1_000_000_000, ids: members.map(\.id), center: center, sw: sw, ne: ne))
        }
        return results
    }
}
