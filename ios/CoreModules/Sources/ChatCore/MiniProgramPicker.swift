import Foundation

#if canImport(SwiftUI) && canImport(WebKit)
import SwiftUI

/// Immutable, process-wide reference data. Postal codes are optional: no
/// inference from a province or an unrelated district with the same name.
struct MiniProgramRegions: Sendable {
    struct Row: Sendable {
        let code: String
        let name: String
        let postcode: String?
        var publicCode: String { code.count < 6 ? code + String(repeating: "0", count: 6 - code.count) : code }
    }
    private let byParent: [String: [Row]]
    let legacyData: String
    private static let index = Task.detached(priority: .userInitiated) { try? MiniProgramRegions() }

    static func load() async -> MiniProgramRegions? { await index.value }

    private init() throws {
        #if SWIFT_PACKAGE
        let bundle = Bundle.module
        #else
        let bundle = Bundle.main
        #endif
        guard let url = bundle.url(forResource: "Regions", withExtension: "tsv", subdirectory: "MiniProgramRegions")
        else {
            throw CocoaError(.fileNoSuchFile)
        }
        let text = try String(contentsOf: url, encoding: .utf8)
        var table: [String: [Row]] = [:]
        for line in text.split(separator: "\n") {
            let fields = line.split(separator: "\t")
            guard fields.count == 4 else { throw CocoaError(.fileReadCorruptFile) }
            table[String(fields[1]), default: []].append(
                .init(
                    code: String(fields[0]), name: String(fields[2]),
                    postcode: fields[3] == "-" ? nil : String(fields[3])))
        }
        guard let provinces = table["0"], !provinces.isEmpty else { throw CocoaError(.fileReadCorruptFile) }
        byParent = table
        // Older WAWebview uses a three-token format and interprets 0000/00
        // suffixes as levels. Only supply groups representable in that format.
        var lines: [String] = []
        for province in provinces {
            let provinceRows = (table[province.code] ?? []).flatMap { city -> [String] in
                guard city.code.count == 4, !city.code.hasSuffix("00") else { return [] }
                let areas = (table[city.code] ?? []).filter {
                    $0.code.count == 6 && $0.code.hasPrefix(city.code) && !$0.code.hasSuffix("00")
                }
                guard !areas.isEmpty else { return [] }
                return ["\(city.publicCode) \(city.name) -"]
                    + areas.map {
                        "\($0.code) \($0.name) \($0.postcode ?? "-")"
                    }
            }
            if !provinceRows.isEmpty {
                lines.append("\(province.publicCode) \(province.name) -")
                lines.append(contentsOf: provinceRows)
            }
        }
        legacyData = lines.joined(separator: "\n")
    }

    func children(_ code: String) -> [Row] { byParent[code] ?? [] }
}

private struct MiniProgramDateRange {
    let time: Bool
    let fields: Int
    let start: [Int]
    let end: [Int]
    let current: [Int]

    init?(_ params: [String: Any], time: Bool) {
        let components = Calendar(identifier: .gregorian).dateComponents(
            [.year, .month, .day, .hour, .minute], from: Date())
        let today =
            time
            ? [components.hour ?? 0, components.minute ?? 0]
            : [components.year ?? 2000, components.month ?? 1, components.day ?? 1]
        let granularity = params["fields"] as? String ?? "day"
        self.time = time
        self.fields = time ? 2 : (granularity == "year" ? 1 : (granularity == "month" ? 2 : 3))
        let range = params["range"] as? [String: Any] ?? [:]
        func parse(_ raw: Any?, fallback: [Int], upper: Bool = false) -> [Int]? {
            guard let value = raw as? String, !value.isEmpty else { return fallback }
            let parts = value.split(separator: time ? ":" : "-", omittingEmptySubsequences: false)
            let numbers = parts.compactMap { Int($0) }
            guard numbers.count == parts.count, !numbers.isEmpty else { return nil }
            if time {
                guard numbers.count == 2, (0...23).contains(numbers[0]), (0...59).contains(numbers[1]) else {
                    return nil
                }
                return numbers
            }
            guard numbers.count <= 3, (1...9999).contains(numbers[0]) else { return nil }
            let month = numbers.count > 1 ? numbers[1] : (upper ? 12 : 1)
            guard (1...12).contains(month) else { return nil }
            let days = Self.monthDays(numbers[0], month)
            let day = numbers.count > 2 ? numbers[2] : (upper ? days : 1)
            guard (1...days).contains(day) else { return nil }
            return [numbers[0], month, day]
        }
        guard let a = parse(range["start"] ?? params["start"], fallback: time ? [0, 0] : [1900, 1, 1]),
            let b = parse(range["end"] ?? params["end"], fallback: time ? [23, 59] : [2100, 12, 31], upper: true),
            !b.lexicographicallyPrecedes(a)
        else { return nil }
        self.start = a
        self.end = b
        let value = parse(params["current"], fallback: today) ?? today
        self.current = value.lexicographicallyPrecedes(a) ? a : b.lexicographicallyPrecedes(value) ? b : value
    }

    static func monthDays(_ y: Int, _ m: Int) -> Int {
        if m == 2 { return y % 400 == 0 || (y % 4 == 0 && y % 100 != 0) ? 29 : 28 }
        return [4, 6, 9, 11].contains(m) ? 30 : 31
    }

    func choices(_ selection: [Int]) -> (columns: [[String]], indices: [Int]) {
        var chosen: [Int] = []
        var columns: [[String]] = []
        var indices: [Int] = []
        for level in 0..<fields {
            let minValue = start.prefix(level).elementsEqual(chosen) ? start[level] : (time ? 0 : 1)
            let maxValue =
                end.prefix(level).elementsEqual(chosen)
                ? end[level] : (time ? 59 : (level == 1 ? 12 : Self.monthDays(chosen[0], chosen[1])))
            let value = min(max(minValue, selection[level]), maxValue)
            columns.append((minValue...maxValue).map { String(format: level == 0 && !time ? "%04d" : "%02d", $0) })
            indices.append(value - minValue)
            chosen.append(value)
        }
        return (columns, indices)
    }
}

/// Normalize only the values confirmed in the current sheet. The host never reads
/// the user's address book, invoices or saved payment details for these forms.
enum MiniProgramManualEntry {
    private static func field(_ value: String?, _ limit: Int, required: Bool = false) -> String? {
        let clean = (value ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard !required || !clean.isEmpty, clean.utf8.count <= limit,
            !clean.unicodeScalars.contains(where: {
                CharacterSet.controlCharacters.contains($0) || $0.properties.isBidiControl
            })
        else { return nil }
        return clean
    }

    static func address(_ input: [String: String], regions: MiniProgramRegions, event: String) -> [String: String]? {
        guard let province = regions.children("0").first(where: { $0.code == input["provinceCode"] }),
            let city = regions.children(province.code).first(where: { $0.code == input["cityCode"] }),
            let area = regions.children(city.code).first(where: { $0.code == input["nationalCode"] }),
            let user = field(input["userName"], 160, required: true),
            let phone = field(input["telNumber"], 36, required: true),
            phone.allSatisfy({ "0123456789+ ()-".contains($0) }),
            (5...20).contains(phone.filter(\.isNumber).count),
            let detail = field(input["detailInfo"], 900, required: true),
            let postal = field(input["postalCode"], 6),
            postal.isEmpty || postal.utf8.count == 6 && postal.utf8.allSatisfy({ (48...57).contains($0) })
        else { return nil }
        var street = ""
        if let code = input["streetCode"], !code.isEmpty {
            guard let row = regions.children(area.code).first(where: { $0.code == code }) else { return nil }
            street = row.name
        }
        let full = detail.hasPrefix(street) ? detail : street + detail
        var result = ["userName": user, "telNumber": phone, "nationalCode": String(area.publicCode.prefix(6))]
        // 3.17.5 uses this historical spelling and renames keys in beforeSuccess.
        let native = event == "openAddress"
        result[native ? "addressPostalCode" : "postalCode"] = postal
        result[native ? "proviceFirstStageName" : "provinceName"] = province.name
        result[native ? "addressCitySecondStageName" : "cityName"] = city.name
        result[native ? "addressCountiesThirdStageName" : "countyName"] = area.name
        result[native ? "addressStreetFourthStageName" : "streetName"] = street
        result[native ? "addressDetailInfo" : "detailInfo"] = full
        result[native ? "addressDetailInfoNew" : "detailInfoNew"] = detail
        return result
    }

    static func invoice(_ input: [String: String]) -> [String: String]? {
        guard let type = input["type"], type == "0" || type == "1",
            let title = field(input["title"], 512, required: true)
        else { return nil }
        var result = ["type": type, "title": title]
        for (key, max) in ["taxNumber": 64, "companyAddress": 900, "telephone": 48, "bankName": 512, "bankAccount": 96]
        {
            guard let value = field(type == "0" ? input[key] : nil, max, required: type == "0" && key == "taxNumber")
            else { return nil }
            result[key] = value
        }
        return result
    }
}

extension MiniProgramRuntimeState {
    @MainActor @Observable
    public final class PickerPromptState: Identifiable {
        public let id = UUID()
        public let callbackId: String
        public let mode: String
        public let headerText: String
        let event: String
        let hostWebviewId: Int
        private let dateRange: MiniProgramDateRange?
        private let regions: MiniProgramRegions?
        private let depth: Int
        private var regionRows: [MiniProgramRegions.Row] = []
        private(set) var columns: [[String]] = []
        private(set) var selected: [Int] = []
        public var array: [String] { columns.first ?? [] }
        public var multiArray: [[String]] { columns }
        public var current: Any? { selection }

        init?(event: String, token: String, page: Int, params: [String: Any], regions: MiniProgramRegions? = nil) {
            self.event = event
            self.callbackId = token
            self.hostWebviewId = page
            self.headerText = String((params["headerText"] as? String ?? "").prefix(120))
            self.regions = regions
            self.depth =
                ["province": 1, "city": 2, "region": 3, "district": 3, "sub-district": 4][
                    params["mode"] as? String ?? ""] ?? 3
            mode =
                switch event {
                case "showDatePickerView": params["mode"] as? String ?? "date"
                case "showAddressPickerView": "region"
                case "showMultiPickerView": "multiSelector"
                default: "selector"
                }
            dateRange = event == "showDatePickerView" ? MiniProgramDateRange(params, time: mode == "time") : nil
            switch event {
            case "showPickerView":
                guard let items = Self.options(params["array"]) else { return nil }
                columns = [items]
                selected = [Self.index(params["current"], count: items.count)]
            case "showMultiPickerView":
                guard let arrays = params["array"] as? [[Any]], (1...12).contains(arrays.count) else { return nil }
                let cursors = params["current"] as? [Any] ?? []
                for (i, list) in arrays.enumerated() {
                    guard let items = Self.options(list) else { return nil }
                    columns.append(items)
                    selected.append(Self.index(i < cursors.count ? cursors[i] : nil, count: items.count))
                }
            case "showDatePickerView":
                guard ["time", "date"].contains(mode), let dateRange else { return nil }
                (columns, selected) = dateRange.choices(dateRange.current)
            case "showAddressPickerView":
                guard regions != nil else { return nil }
                let values = (params["current"] as? [Any] ?? []).map { String(describing: $0) }
                rebuildRegions(values)
                guard !columns.isEmpty else { return nil }
            default: return nil
            }
        }

        private static func options(_ input: Any?) -> [String]? {
            guard let raw = input as? [Any], raw.count <= 10_000 else { return nil }
            let items = raw.compactMap { value -> String? in
                if let text = value as? String, text.utf8.count <= 4096 { return text }
                return (value as? NSNumber)?.stringValue
            }
            return raw.count == items.count ? items : nil
        }

        private static func index(_ value: Any?, count: Int) -> Int {
            let n = value as? Int ?? Int(value as? String ?? "") ?? 0
            return max(0, min(count - 1, n))
        }

        private func rebuildRegions(_ initial: [String]) {
            guard let regions else { return }
            var parent = "0"
            var rows: [MiniProgramRegions.Row] = []
            var options: [[String]] = []
            var indexes: [Int] = []
            for i in 0..<depth {
                let candidates = regions.children(parent)
                if candidates.isEmpty { break }
                let value = i < initial.count ? initial[i] : ""
                let index =
                    candidates.firstIndex { $0.name == value || $0.publicCode == value || $0.code == value } ?? 0
                let row = candidates[index]
                rows.append(row)
                options.append(candidates.map(\.name))
                indexes.append(index)
                parent = row.code
            }
            columns = options
            selected = indexes
            regionRows = rows
        }

        var canConfirm: Bool { !columns.isEmpty && !columns.contains(where: \.isEmpty) }

        var selection: Any? {
            guard canConfirm else { return nil }
            switch mode {
            case "multiSelector": return selected
            case "region":
                var value: [String: Any] = [
                    "value": regionRows.map(\.name),
                    "code": regionRows.enumerated().map { i, row in
                        i < 3 ? String(row.publicCode.prefix(6)) : row.publicCode
                    },
                ]
                if let postal = regionRows.prefix(3).last?.postcode { value["postcode"] = postal }
                return value
            case "date", "time":
                return selected.indices.map { columns[$0][selected[$0]] }.joined(separator: mode == "time" ? ":" : "-")
            default: return selected.first
            }
        }

        @discardableResult
        func select(column: Int, index: Int) -> Bool {
            guard columns.indices.contains(column), columns[column].indices.contains(index), selected[column] != index
            else { return false }
            selected[column] = index
            if let range = dateRange {
                let numbers = selected.indices.map { Int(columns[$0][selected[$0]]) ?? 0 }
                (columns, selected) = range.choices(numbers)
            } else if let regions {
                let parent = column == 0 ? "0" : regionRows[column - 1].code
                let codes = regionRows.prefix(column).map(\.code) + [regions.children(parent)[index].code]
                rebuildRegions(codes)
            }
            return true
        }

        func update(_ p: [String: Any]) -> Bool {
            guard mode == "multiSelector", let column = p["column"] as? Int, columns.indices.contains(column),
                let items = Self.options(p["array"])
            else { return false }
            columns[column] = items
            selected[column] = Self.index(p["current"] ?? selected[column], count: items.count)
            return true
        }

        func response(_ value: Any?) -> [String: Any] {
            guard let value else { return ["errMsg": "\(event):fail cancel"] }
            switch mode {
            case "selector":
                guard let index = value as? Int, array.indices.contains(index) else {
                    return ["errMsg": "\(event):fail invalid selection"]
                }
                return ["errMsg": "\(event):ok", "index": index]
            case "multiSelector":
                guard let indices = value as? [Int], indices.count == columns.count,
                    indices.indices.allSatisfy({ columns[$0].indices.contains(indices[$0]) })
                else {
                    return ["errMsg": "\(event):fail invalid selection"]
                }
                return ["errMsg": "\(event):ok", "current": indices]
            default:
                guard let result = selection else { return ["errMsg": "\(event):fail no data"] }
                return ["errMsg": "\(event):ok", "value": result]
            }
        }
    }
}
#endif
