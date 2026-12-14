import Foundation

#if canImport(WebKit) && canImport(SwiftUI)

// CloudBase's public document API (not the admin API). Only allow operations
// exposed by this adapter, not an arbitrary command string or a second database.
extension MiniProgramCloud {
    private static func number(_ value: Any?, _ range: ClosedRange<Int>) -> Int? {
        guard let i = value as? Int, let n = value as? NSNumber, CFGetTypeID(n) != CFBooleanGetTypeID(),
            range.contains(i)
        else { return nil }
        return i
    }
    private static func field(_ value: String) -> Bool {
        guard (1...128).contains(value.utf8.count) else { return false }
        return value.split(separator: ".", omittingEmptySubsequences: false).allSatisfy {
            !$0.isEmpty && !["__proto__", "prototype", "constructor"].contains(String($0)) && !$0.contains("$")
                && !$0.contains("\0")
        }
    }

    /// Bound nesting before interpreting any operator. A literal document is
    /// not a query: operators are prohibited there except typed EJSON values.
    private static func document(_ raw: Any, level: Int = 0, filter: Bool = false) throws {
        guard level <= 16 else { throw Failure.invalid }
        if let array = raw as? [Any] {
            guard array.count <= 500 else { throw Failure.invalid }
            for item in array { try document(item, level: level + 1, filter: filter) }
            return
        }
        guard let obj = raw as? Object else { return }
        guard obj.count <= 256 else { throw Failure.invalid }
        if obj.count == 1, let value = obj["$regularExpression"] {
            guard filter, level > 0, let args = value as? [String: String], args.count == 2,
                let pattern = args["pattern"], (1...256).contains(pattern.utf8.count), !pattern.contains("\0"),
                let flags = args["options"], flags.allSatisfy({ "imsx".contains($0) }), Set(flags).count == flags.count
            else { throw Failure.invalid }
            return
        }
        if obj.count == 1, let value = obj["$tcb_server_date"] {
            guard !filter, level > 0, let args = value as? Object, args.count == 1,
                number(args["offset"], -9_007_199_254_740_991...9_007_199_254_740_991) != nil
            else { throw Failure.invalid }
            return
        }
        if obj.count == 1, let value = obj["$date"] {
            guard level > 0,
                (value as? String).flatMap({ ISO8601DateFormatter().date(from: $0) }) != nil
                    || (value as? [String: String])?["$numberLong"].flatMap({ Int64($0) }) != nil
            else { throw Failure.invalid }
            return
        }
        if obj.count == 1, let value = obj["$oid"] {
            guard level > 0, let hex = value as? String, hex.utf8.count == 24,
                hex.utf8.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) || (65...70).contains($0) })
            else { throw Failure.invalid }
            return
        }
        for (key, value) in obj {
            if key.hasPrefix("$") {
                guard filter else { throw Failure.invalid }
                switch key {
                case "$and", "$or", "$nor":
                    guard let items = value as? [Object], (1...64).contains(items.count),
                        items.allSatisfy({ !$0.isEmpty })
                    else { throw Failure.invalid }
                case "$in", "$nin", "$all": guard value is [Any] else { throw Failure.invalid }
                case "$exists":
                    guard let flag = value as? NSNumber, CFGetTypeID(flag) == CFBooleanGetTypeID() else {
                        throw Failure.invalid
                    }
                case "$mod":
                    guard let pair = value as? [Any], pair.count == 2,
                        let divisor = number(pair[0], Int.min...Int.max), divisor != 0,
                        number(pair[1], Int.min...Int.max) != nil
                    else { throw Failure.invalid }
                case "$eq", "$ne", "$gt", "$gte", "$lt", "$lte", "$size", "$elemMatch", "$not": break
                default: throw Failure.invalid
                }
            } else if !field(key) {
                throw Failure.invalid
            }
            try document(value, level: level + 1, filter: filter)
        }
    }

    private static func patch(_ data: Object) throws -> Object {
        guard data.count <= 256 else { throw Failure.invalid }
        var fields = [String: Object]()
        for (field, value) in data {
            guard Self.field(field), field != "_id", !field.hasPrefix("_id."),
                field != "_openid", !field.hasPrefix("_openid.")
            else { throw Failure.invalid }
            var op = "$set"
            var argument = value
            if let command = value as? Object, command.count == 1, let (name, v) = command.first,
                ["$inc", "$mul", "$push", "$pull", "$pullAll", "$addToSet", "$unset", "$set", "$pop", "$min", "$max"]
                    .contains(name)
            {
                op = name
                argument = v
                if name == "$pullAll" && !(v is [Any]) { throw Failure.invalid }
                if name == "$pop" { guard let n = number(v, -1...1), n != 0 else { throw Failure.invalid } }
                if name == "$inc" || name == "$mul" {
                    guard let number = v as? NSNumber, CFGetTypeID(number) != CFBooleanGetTypeID() else {
                        throw Failure.invalid
                    }
                }
            }
            if let each = argument as? Object, let list = each["$each"] as? [Any], op == "$push" || op == "$addToSet" {
                guard !list.isEmpty,
                    each.count == 1 || (each.count == 2 && op == "$push" && number(each["$position"], 0...0) == 0)
                else { throw Failure.invalid }
                try document(list)
            } else {
                try document(argument, level: 1, filter: op == "$pull")
            }
            fields[op, default: [:]][field] = argument
        }
        guard !fields.isEmpty else { throw Failure.invalid }
        return fields
    }

    private static func pipeline(_ input: Any?) throws -> [Object] {
        guard let steps = input as? [Object], (1...24).contains(steps.count) else { throw Failure.invalid }
        for item in steps {
            guard item.count == 1, let (op, arg) = item.first else { throw Failure.invalid }
            switch op {
            case "$match":
                guard arg is Object else { throw Failure.invalid }
                try document(arg, filter: true)
            case "$skip", "$limit": guard number(arg, 0...10000) != nil else { throw Failure.invalid }
            case "$count": guard let key = arg as? String, field(key) else { throw Failure.invalid }
            case "$unwind":
                guard let key = arg as? String, key.hasPrefix("$"), field(String(key.dropFirst())) else {
                    throw Failure.invalid
                }
            case "$sort", "$project":
                guard let values = arg as? Object, !values.isEmpty, values.allSatisfy({ field($0.key) }) else {
                    throw Failure.invalid
                }
                for value in values.values {
                    if op == "$sort" {
                        guard let n = number(value, -1...1), n != 0 else { throw Failure.invalid }
                    } else {
                        try document(value)
                    }
                }
            case "$group":
                guard let values = arg as? Object, values["_id"] != nil else { throw Failure.invalid }
                for (k, v) in values {
                    guard field(k) else { throw Failure.invalid }
                    if k == "_id" {
                        try document(v)
                        continue
                    }
                    guard let group = v as? Object, group.count == 1, let (fn, expr) = group.first,
                        ["$avg", "$sum", "$max", "$min", "$first", "$last", "$push", "$addToSet"].contains(fn)
                    else { throw Failure.invalid }
                    try document(expr)
                }
            default: throw Failure.denied
            }
        }
        return steps
    }

    private static func JSONItem(_ name: String, _ value: Any) throws -> URLQueryItem {
        guard JSONSerialization.isValidJSONObject(value),
            let data = try? JSONSerialization.data(withJSONObject: value, options: [.sortedKeys]), data.count <= 16384
        else { throw Failure.invalid }
        return .init(name: name, value: String(decoding: data, as: UTF8.self))
    }

    func databaseOperation(_ method: String, _ p: Object, transactionID: String?) throws -> Operation {
        guard let collection = p["collection"] as? String, binding.collections.contains(collection),
            p["transaction"] == nil || transactionID != nil
        else { throw Failure.denied }
        var path = Self.databaseRoot + "/collections/" + collection + "/documents"
        let single = p["doc"] != nil
        if single {
            guard let id = p["doc"] as? String, (1...128).contains(id.utf8.count), id != ".", id != "..",
                !id.contains("/"), !id.contains("\\"), !id.contains("%"), !id.contains("#"), !id.contains("?"),
                !id.unicodeScalars.contains(where: {
                    CharacterSet.controlCharacters.contains($0) || $0.properties.isBidiControl
                })
            else { throw Failure.invalid }
            path += "/" + id
        }
        guard let filter = (p["query"] ?? Object()) as? Object, filter.isEmpty || !single else { throw Failure.invalid }
        try Self.document(filter, filter: true)
        var txBody = Object()
        var query = [URLQueryItem]()
        if let transactionID {
            txBody["transactionId"] = transactionID
            query.append(.init(name: "transactionId", value: transactionID))
        }
        let paged = ["offset", "limit", "order"].contains(where: { p[$0] != nil })
        if method == "database.get" || method == "database.count" {
            guard !single || (!paged && method == "database.get") else { throw Failure.invalid }
            if !single {
                query.append(try Self.JSONItem("query", filter))
                if method == "database.count" {
                    query.append(.init(name: "count", value: "true"))
                } else {
                    guard let skip = Self.number(p["offset"] ?? 0, 0...1_000_000),
                        let limit = Self.number(p["limit"] ?? 20, 1...100)
                    else { throw Failure.invalid }
                    query += [.init(name: "offset", value: String(skip)), .init(name: "limit", value: String(limit))]
                    if let raw = p["order"] {
                        guard let rows = raw as? [[String: String]], (1...12).contains(rows.count),
                            rows.allSatisfy({
                                $0.count == 2 && Self.field($0["field"] ?? "")
                                    && ["asc", "desc"].contains($0["direction"] ?? "")
                            })
                        else { throw Failure.invalid }
                        query.append(try Self.JSONItem("order", rows))
                    }
                }
            }
            if let raw = p["projection"] {
                guard let fields = raw as? Object, (1...128).contains(fields.count), fields.keys.allSatisfy(Self.field)
                else { throw Failure.invalid }
                var projection = [String: Int]()
                for (key, flag) in fields {
                    guard let value = flag as? NSNumber,
                        CFGetTypeID(value) == CFBooleanGetTypeID() || Self.number(flag, 0...1) != nil
                    else { throw Failure.invalid }
                    projection[key] = value.boolValue ? 1 : 0
                }
                query.append(try Self.JSONItem("projection", projection))
            }
            return .init(method: "GET", path: path, query: query)
        }
        guard !paged, p["projection"] == nil else { throw Failure.invalid }
        if method == "database.aggregate" {
            guard !single, filter.isEmpty, transactionID == nil else { throw Failure.invalid }
            return .init(
                method: "POST", path: path + "/aggregations", body: ["pipeline": try Self.pipeline(p["pipeline"])])
        }
        guard binding.allowWrites else { throw Failure.denied }
        let target = single ? "集合 \(collection) 的文档 \(p["doc"] as? String ?? "")" : "集合 \(collection) 中匹配条件的文档"
        switch method {
        case "database.add":
            guard !single, filter.isEmpty, let raw = p["data"] else { throw Failure.invalid }
            let items: [Object]
            if let row = raw as? Object {
                items = [row]
            } else if let rows = raw as? [Object] {
                items = rows
            } else {
                throw Failure.invalid
            }
            guard (1...20).contains(items.count),
                items.allSatisfy({ row in
                    !row.isEmpty
                        && !row.keys.contains { $0 == "_openid" || $0.hasPrefix("_openid.") || $0.hasPrefix("_id.") }
                })
            else { throw Failure.invalid }
            for item in items { try Self.document(item) }
            txBody["data"] = items
            return .init(
                method: "POST", path: path, body: txBody, confirmation: "向集合 \(collection) 添加 \(items.count) 条文档。",
                expected: [201])
        case "database.set", "database.update":
            guard single || (!filter.isEmpty && method == "database.update"), let data = p["data"] as? Object,
                !data.isEmpty
            else { throw Failure.invalid }
            let replace = method == "database.set"
            if replace {
                guard
                    !data.keys.contains(where: {
                        $0 == "_id" || $0.hasPrefix("_id.") || $0 == "_openid" || $0.hasPrefix("_openid.")
                    })
                else { throw Failure.invalid }
                try Self.document(data)
                txBody["data"] = data
            } else {
                txBody["data"] = try Self.patch(data)
            }
            txBody["replaceMode"] = replace
            txBody["upsert"] = replace
            if !single {
                txBody["query"] = filter
                txBody["multi"] = true
            }
            return .init(
                method: "PATCH", path: path, body: txBody, confirmation: (replace ? "新增或覆盖" : "更新") + target + "。")
        case "database.remove":
            if single { return .init(method: "DELETE", path: path, query: query, confirmation: "删除" + target + "。") }
            guard !filter.isEmpty else { throw Failure.denied }
            txBody["query"] = filter
            txBody["multi"] = true
            return .init(
                method: "POST", path: path + "/remove", body: txBody, confirmation: "批量删除" + target + "，可能包含多条记录。")
        default: throw Failure.invalid
        }
    }

    static func databaseResponse(_ method: String, _ p: Object, _ reply: Response) throws -> Object {
        let body = try reply.object()
        func count(_ key: String) throws -> Int {
            guard let n = number(body[key], 0...Int.max) else { throw Failure.malformed }
            return n
        }
        let payload: Object
        switch method {
        case "database.get":
            if p["doc"] != nil {
                payload = ["data": body]
            } else {
                guard let list = body["list"] as? [Object], list.count <= 100 else { throw Failure.malformed }
                payload = ["data": list]
            }
        case "database.aggregate":
            guard let rows = body["list"] as? [Object] else { throw Failure.malformed }
            payload = ["list": rows]
        case "database.count": payload = ["total": try count("total")]
        case "database.add":
            let size = (p["data"] as? [Object])?.count ?? 1
            guard let ids = body["insertedIds"] as? [String], ids.count == size, ids.allSatisfy({ !$0.isEmpty }) else {
                throw Failure.malformed
            }
            payload = p["data"] is [Object] ? ["_ids": ids] : ["_id": ids[0]]
        case "database.set", "database.update":
            let updated = try count("updated")
            if method == "database.set" {
                let created = (body["upsert_id"] as? String)?.isEmpty == false ? 1 : 0
                guard let id = p["doc"] else { throw Failure.malformed }
                payload = ["_id": id, "stats": ["created": created, "updated": updated]]
            } else {
                payload = ["stats": ["updated": updated]]
            }
        case "database.remove": payload = ["stats": ["removed": try count("deleted")]]
        default: throw Failure.invalid
        }
        return withID(payload, reply.requestID)
    }
}
#endif
