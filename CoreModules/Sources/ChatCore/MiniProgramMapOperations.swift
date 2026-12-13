import Foundation

/// WAWebview component ids are page-local. Mutations are staged in a value
/// copy, so malformed marker/shape batches cannot partially replace the map.
enum MiniProgramMapOperations {
    typealias Params = [String: Any]

    static func id(_ params: Params) -> String? {
        key(params["mapId"] ?? params["viewId"] ?? params["id"])
    }

    static func run(_ event: String, params p: Params, page: Int, maps: inout [MiniProgramMapState]) -> Params {
        func fail(_ reason: String = "invalid parameters") -> Params { ["errMsg": "\(event):fail \(reason)"] }
        func ok(_ details: Params = [:]) -> Params { details.merging(["errMsg": "\(event):ok"]) { _, b in b } }
        guard page > 0, let key = id(p) else { return fail() }
        let op = event.replacingOccurrences(of: "XWebMap", with: "Map")
        let index = maps.firstIndex(where: { $0.hostWebviewId == page && $0.id == key })
        let inserting = op == "insertMap"
        guard inserting ? index == nil && maps.count < 32 : index != nil else { return fail("missing or duplicate map") }
        var map = index.map { maps[$0] } ?? MiniProgramMapState(id: key, hostWebviewId: page)
        switch op {
        case "removeMap":
            if let index { maps.remove(at: index) }
            return ok()
        case "insertMap", "updateMap":
            if inserting {
                map.numeric = (p["mapId"] ?? p["viewId"] ?? p["id"]) is Int
                guard p["centerLatitude"] != nil, p["centerLongitude"] != nil else { return fail() }
            }
            guard let pos = (p["position"] ?? Params()) as? Params,
                  let x = number(pos["left"] ?? map.frame.minX),
                  let y = number(pos["top"] ?? map.frame.minY),
                  let w = number(pos["width"] ?? map.frame.width),
                  let h = number(pos["height"] ?? map.frame.height),
                  let heading = number(p["rotate"] ?? map.heading), abs(heading) <= 3600,
                  let pitch = number(p["skew"] ?? map.pitch), (0...80).contains(pitch),
                  let low = number(p["minScale"] ?? map.minScale),
                  let high = number(p["maxScale"] ?? map.maxScale), low <= high,
                  high >= 3, low <= 20 else { return fail() }
            map.minScale = max(3,low)
            map.maxScale = min(20,high)
            map.heading = (heading.truncatingRemainder(dividingBy:360) + 360).truncatingRemainder(dividingBy:360)
            map.pitch = pitch
            map.allowRotate = p["enableRotate"] as? Bool ?? map.allowRotate
            map.allowPitch = p["enableOverlooking"] as? Bool ?? map.allowPitch
            map.showCompass = p["showCompass"] as? Bool ?? map.showCompass
            map.showScale = p["showScale"] as? Bool ?? map.showScale
            map.traffic = p["enableTraffic"] as? Bool ?? map.traffic
            map.satellite = p["enableSatellite"] as? Bool ?? map.satellite
            map.poi = p["enablePoi"] as? Bool ?? map.poi
            map.building = p["enable3D"] as? Bool ?? p["enableBuilding"] as? Bool ?? map.building
            map.hidden = p["hide"] as? Bool ?? map.hidden
            guard abs(x) < 100_000, abs(y) < 100_000,
                  (0...8192).contains(w), (0...8192).contains(h), map.hidden || (w > 0 && h > 0) else { return fail() }
            map.frame = CGRect(x: x, y: y, width: w, height: h)
            if ["centerLatitude","centerLongitude","scale","minScale","maxScale","rotate","skew"].contains(where: { p[$0] != nil }) {
                let lat = p["centerLatitude"] ?? map.centerLatitude, lon = p["centerLongitude"] ?? map.centerLongitude
                guard let point = MiniProgramMapPoint(["latitude":lat, "longitude":lon]),
                      let scale = number(p["scale"] ?? map.scale) else { return fail() }
                map.centerLatitude = point.latitude
                map.centerLongitude = point.longitude
                map.scale = max(map.minScale, min(map.maxScale, scale))
                map.revision += 1
                map.viewport = nil
            }
            map.showLocation = p["showLocation"] as? Bool ?? map.showLocation
            map.allowZoom = p["enableZoom"] as? Bool ?? map.allowZoom
            map.allowScroll = p["enableScroll"] as? Bool ?? map.allowScroll
            if let raw = p["markers"] {
                guard let markers = markers(raw, replacing: []) else { return fail() }
                map.markers = markers
            }
        case "addMapMarkers", "updateMapMarkers":
            let old = p["clear"] as? Bool == true ? [] : map.markers
            guard let raw = p["markers"], let merged = markers(raw, replacing: old) else { return fail() }
            map.markers = merged
        case "removeMapMarkers", "removeMapLines":
            guard let raw = (op == "removeMapMarkers" ? (p["markers"] ?? p["markerIds"]) : p["lines"]) as? [Any] else { return fail() }
            guard raw.count <= 2000 else { return fail() }
            let identifiers = raw.compactMap { Self.key(($0 as? Params)?["id"] ?? $0) }
            guard identifiers.count == raw.count else { return fail() }
            let ids = Set(identifiers)
            if op == "removeMapMarkers" { map.markers.removeAll { ids.contains($0.id) } }
            else { map.lines.removeAll { ids.contains($0.id) } }
        case "addMapCircles", "addMapLines", "addMapPolygons":
            let field = op == "addMapCircles" ? "circles" : op == "addMapLines" ? "lines" : "polygons"
            let existing = field == "lines" && p["clear"] as? Bool != true ? map.lines : []
            guard let items = p[field] as? [Params], items.count <= 500 else { return fail() }
            var shapes = existing
            for (i, item) in items.enumerated() {
                guard let shapeId = Self.key(item["id"] ?? i) else { return fail() }
                shapes.removeAll { $0.id == shapeId }
                if item["visible"] as? Bool == false { continue }
                let points: [MiniProgramMapPoint]
                var radius: Double = 0
                if field == "circles" {
                    guard let center = MiniProgramMapPoint(item), let r = number(item["radius"]),
                          (0...20_000_000).contains(r) else { return fail() }
                    points = [center]; radius = r
                } else {
                    guard let list = item["points"] as? [Params], list.count <= 10_000,
                          list.count >= (field == "lines" ? 2 : 3) else { return fail() }
                    points = list.compactMap(MiniProgramMapPoint.init)
                    guard points.count == list.count else { return fail() }
                }
                guard let width = number(item["width"] ?? item["strokeWidth"] ?? 1), (0...128).contains(width) else { return fail() }
                shapes.append(.init(id: shapeId, points: points, radius: radius,
                                    stroke: (item["strokeColor"] ?? item["color"]) as? String ?? "#000000FF",
                                    fill: item["fillColor"] as? String ?? "#00000000", width: width,
                                    dotted: item["dottedLine"] as? Bool == true))
            }
            guard shapes.count <= 500, shapes.reduce(0, { $0 + $1.points.count }) <= 25_000 else { return fail() }
            if field == "circles" { map.circles = shapes }
            else if field == "lines" { map.lines = shapes }
            else { map.polygons = shapes }
        case "includeMapPoints":
            guard let list = p["points"] as? [Params], !list.isEmpty, list.count <= 10_000 else { return fail() }
            let points = list.compactMap(MiniProgramMapPoint.init)
            guard points.count == list.count, fit(points, padding: p["padding"] as? [NSNumber] ?? [], in: &map) else { return fail() }
        case "moveToMapLocation":
            guard let point = MiniProgramMapPoint(p) else { return fail() }
            map.centerLatitude = point.latitude; map.centerLongitude = point.longitude
            map.viewport = nil; map.revision += 1
        case "translateMapMarker", "moveMapMarkerAlong":
            guard let animation = MiniProgramMarkerMotion(event:op, params:p, map:map),
                  let i = map.markers.firstIndex(where: { $0.id == animation.original.id }) else { return fail() }
            map.markers[i] = animation.marker(at:animation.duration)
        case "getMapMarker":
            guard let id = Self.key(p["markerId"]), let marker = map.markers.first(where: { $0.id == id }) else { return fail("missing marker") }
            return ok(["pos":["latitude":marker.latitude,"longitude":marker.longitude]])
        case "initMapMarkerCluster":
            guard let grid = number(p["gridSize"] ?? 60), (8...512).contains(grid) else { return fail() }
            map.clusterOptions = MiniProgramMapClusterOptions(grid:grid, zoom:p["zoomOnClick"] as? Bool ?? true,
                defaultStyle:p["enableDefaultStyle"] as? Bool ?? true)
        case "addMapControls":
            guard let batch = p["controls"] as? [Params], batch.count <= 32 else { return fail() }
            let controls = batch.enumerated().compactMap { MiniProgramMapControl($0.element,ordinal:$0.offset) }
            guard controls.count == batch.count, Set(controls.map(\.id)).count == batch.count else { return fail() }
            map.controls = controls
        case "addMapGroundOverlay", "updateMapGroundOverlay":
            guard let ground = MiniProgramMapGround(p) else { return fail() }
            if let index = map.ground.firstIndex(where: { $0.id == ground.id }) {
                guard op == "updateMapGroundOverlay" else { return fail("duplicate overlay") }
                map.ground[index] = ground
            } else {
                guard op == "addMapGroundOverlay", map.ground.count < 8 else { return fail("missing or too many overlays") }
                map.ground.append(ground)
            }
            map.ground.sort { $0.z < $1.z }
        case "removeMapGroundOverlay":
            guard let id = Self.key(p["id"]),let i = map.ground.firstIndex(where: { $0.id == id }) else { return fail("missing overlay") }
            map.ground.remove(at:i)
        case "addMapArc":
            guard let arc = arc(p), map.arcs.count < 128, !map.arcs.contains(where: { $0.id == arc.id }) else { return fail() }
            map.arcs.append(arc)
        case "removeMapArc":
            guard let id = Self.key(p["id"]), let i = map.arcs.firstIndex(where: { $0.id == id }) else { return fail("missing arc") }
            map.arcs.remove(at:i)
        case "setMapBoundary":
            guard let bounds = MiniProgramMapBounds(p) else { return fail() }
            map.boundary = bounds
            map.viewport = nil; map.revision += 1
        case "setMapCenterOffset":
            guard let values = p["offset"] as? [Any], values.count == 2,
                  let x = number(values[0]), let y = number(values[1]), (0...1).contains(x), (0...1).contains(y)
            else { return fail() }
            map.offset = CGPoint(x:x,y:y)
            map.viewport = nil; map.revision += 1
        case "getMapRotate": return ok(["rotate": map.heading])
        case "getMapSkew": return ok(["skew": map.pitch])
        case "hasUseShowLocation": return ok(["useShowLocation": map.showLocation])
        case "getMapCenterLocation":
            return ok(["latitude": map.centerLatitude, "longitude": map.centerLongitude])
        case "getMapRegion":
            guard let viewport = map.viewport else { return fail("viewport not ready") }
            return ok(viewport.region)
        case "getMapScale": return ok(["scale": map.scale])
        default: return fail("unsupported")
        }
        let paths = map.imagePaths
        guard paths.count <= 64 else { return fail("too many images") }
        map.images = map.images.filter { paths.contains($0.key) }
        if let index { maps[index] = map } else { maps.append(map) }
        return inserting ? ok(["containerId": map.identifier]) : ok()
    }

    private static func markers(_ raw: Any, replacing old: [MiniProgramMapMarker]) -> [MiniProgramMapMarker]? {
        guard let items = raw as? [Params], items.count <= 2000 else { return nil }
        var result = old
        var indices: [String: Int] = [:]
        for (i, item) in result.enumerated() { indices[item.id] = i }
        for (ordinal, item) in items.enumerated() {
            let key = item["id"] ?? ordinal
            guard let id = Self.key(key) else { return nil }
            let previous = indices[id].map { result[$0] }
            let point = MiniProgramMapPoint(item)
            guard let lat = point?.latitude ?? previous?.latitude, let lon = point?.longitude ?? previous?.longitude,
                  point != nil || (item["latitude"] == nil && item["longitude"] == nil),
                  !id.isEmpty, id.utf8.count <= 128 else { return nil }
            let label = item["title"] as? String ?? (item["callout"] as? Params)?["content"] as? String ?? previous?.title ?? ""
            let anchor = item["anchor"] as? Params ?? [:]
            guard let rotation = number(item["rotate"] ?? previous?.rotation ?? 0), abs(rotation) <= 1_000_000,
                  let w = number(item["width"] ?? previous?.size.width ?? 28), (0...1024).contains(w),
                  let h = number(item["height"] ?? previous?.size.height ?? 28), (0...1024).contains(h),
                  let alpha = number(item["alpha"] ?? previous?.alpha ?? 1),(0...1).contains(alpha),
                  let x = number(anchor["x"] ?? previous?.anchor.x ?? 0.5), (0...1).contains(x),
                  let y = number(anchor["y"] ?? previous?.anchor.y ?? 1), (0...1).contains(y) else { return nil }
            var marker = MiniProgramMapMarker(id:id, latitude:lat, longitude:lon, title:String(label.prefix(256)),
                                              numeric:key is Int, rotation:rotation)
            marker.icon = item["iconPath"] as? String ?? previous?.icon
            if let path = marker.icon {
                guard path.utf8.count <= 4096 else { return nil }
                if path.isEmpty { marker.icon = nil }
            }
            marker.size = CGSize(width:w == 0 ? 28 : w,height:h == 0 ? 28 : h)
            marker.alpha = alpha
            marker.anchor = CGPoint(x:x,y:y)
            marker.callout = ((item["callout"] as? Params)?["content"] as? String).map {String($0.prefix(256))} ?? previous?.callout
            marker.label = ((item["label"] as? Params)?["content"] as? String).map {String($0.prefix(256))} ?? previous?.label
            let display = (item["callout"] as? Params)?["display"]
            marker.alwaysShow = display == nil ? previous?.alwaysShow ?? false : display as? String == "ALWAYS" || number(display) == 1
            marker.joinCluster = item["joinCluster"] as? Bool ?? previous?.joinCluster ?? false
            if let index = indices[id] { result[index] = marker }
            else { indices[id] = result.count; result.append(marker) }
        }
        return result.count <= 2000 ? result : nil
    }

    private static func fit(_ points: [MiniProgramMapPoint], padding: [NSNumber], in map: inout MiniProgramMapState) -> Bool {
        guard padding.isEmpty || padding.count == 4, padding.allSatisfy({ $0.doubleValue >= 0 }) else { return false }
        let pad = padding.isEmpty ? [0.0, 0, 0, 0] : padding.map(\.doubleValue)
        let w = map.frame.width - pad[1] - pad[3], h = map.frame.height - pad[0] - pad[2]
        guard w > 0, h > 0, let first = points.first else { return false }
        var north = first.latitude, south = north, east = first.longitude, west = east
        for point in points {
            north = max(north, point.latitude); south = min(south, point.latitude)
            let delta = point.longitude - first.longitude
            let lon = point.longitude + (delta > 180 ? -360 : delta < -180 ? 360 : 0)
            west = min(west, lon); east = max(east, lon)
        }
        let cosLat = max(0.05, cos((north + south) * .pi / 360))
        let degrees = max((east - west) / w, (north - south) / (h * cosLat))
        if degrees > 0 { map.scale = max(map.minScale, min(map.maxScale, log2(360 / (256 * degrees)))) }
        let dpp = 360 / (256 * pow(2, map.scale))
        let center = (west + east + (pad[1] - pad[3]) * dpp) / 2
        map.centerLongitude = center > 180 ? center - 360 : (center < -180 ? center + 360 : center)
        map.centerLatitude = max(-90, min(90, (north + south + (pad[0] - pad[2]) * dpp * cosLat) / 2))
        map.revision += 1
        map.viewport = nil
        return true
    }
}
