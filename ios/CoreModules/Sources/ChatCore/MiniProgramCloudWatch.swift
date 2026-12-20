import Foundation

#if canImport(WebKit) && canImport(SwiftUI)

extension MiniProgramCloud {
    /// Compatibility mode only. These are observations of a bounded query,
    /// not a server change stream. Never claim a window eviction is a delete.
    struct SnapshotWindow {
        let limit: Int
        private let filtered: Bool
        private var sequence = 0
        private var ids = [String]()
        private var values = [String: Data]()
        private var documents = [String: Object]()

        init(limit: Int, filtered: Bool) {
            self.limit = limit
            self.filtered = filtered
        }

        mutating func accept(_ rows: [Object]) throws -> Object? {
            guard rows.count <= limit else { throw Failure.malformed }
            var next = [String: Data]()
            var items = [String: Object]()
            var order = [String]()
            var bytes = 0
            for row in rows {
                guard let id = row["_id"] as? String, (1...256).contains(id.utf8.count), next[id] == nil,
                    let data = try? JSONSerialization.data(withJSONObject: row, options: [.sortedKeys])
                else { throw Failure.malformed }
                bytes += data.count
                guard bytes <= 512 * 1024 else { throw Failure("snapshot too large") }
                next[id] = data
                items[id] = row
                order.append(id)
            }
            let initial = sequence == 0
            guard initial || ids != order || values != next else { return nil }
            sequence += 1
            var changes = [Object]()
            func emit(_ id: String, _ row: Object, _ change: String, _ queue: String) {
                changes.append(["id": sequence, "docId": id, "doc": row, "queueType": queue, "dataType": change])
            }
            for id in ids where next[id] == nil {
                if let row = documents[id] {
                    emit(id, row, filtered || order.count == limit ? "limit" : "remove", "dequeue")
                }
            }
            for (id, row) in zip(order, rows) where next[id] != values[id] {
                if initial {
                    emit(id, row, "init", "init")
                } else if values[id] == nil {
                    emit(id, row, filtered || ids.count == limit ? "limit" : "add", "enqueue")
                } else {
                    emit(id, row, "update", "update")
                }
            }
            ids = order
            documents = items
            values = next
            var result: Object = ["mode": "snapshot", "id": sequence, "docs": rows, "docChanges": changes]
            if initial { result["type"] = "init" }
            return result
        }
    }

    struct Observation {
        let token: UUID
        let task: Task<Void, Never>
    }

    func observeSnapshot(_ args: Object) throws {
        guard binding.allowSnapshotWatch else { throw Failure("snapshot watch not authorized") }
        guard let id = args["id"] as? String, Binding.resource(id), observations[id] == nil,
            observations.count < 4, var params = args["source"] as? Object, params["offset"] == nil,
            params["transaction"] == nil,
            Set(params.keys).isSubset(of: ["collection", "doc", "query", "order", "limit", "projection"])
        else { throw Failure.invalid }
        // Reuse all normal get checks, including document ID validation, before
        // translating a single document to a zero-or-one-row query.
        _ = try databaseOperation("database.get", params, transactionID: nil)
        if let projection = params["projection"] as? Object, let flag = projection["_id"] as? NSNumber,
            !flag.boolValue
        {
            throw Failure.invalid
        }
        let single = params["doc"] != nil
        if let doc = params.removeValue(forKey: "doc") {
            params["query"] = ["_id": doc]
            params["limit"] = 1
        }
        let limit = params["limit"] as? Int ?? 100
        params["limit"] = limit
        var order = params["order"] as? [[String: String]] ?? []
        if !order.contains(where: { $0["field"] == "_id" }) {
            order.append(["field": "_id", "direction": "asc"])
        }
        params["order"] = order
        let op = try databaseOperation("database.get", params, transactionID: nil)
        let filtered = !single && (params["query"] as? Object)?.isEmpty == false
        let token = UUID()
        let task = Task { @MainActor [weak self] in
            var window = SnapshotWindow(limit: limit, filtered: filtered)
            do {
                while !Task.isCancelled {
                    guard let self, self.observations[id]?.token == token else { return }
                    let response = try await self.send(op)
                    try self.check()
                    guard self.observations[id]?.token == token else { return }
                    guard let rows = try response.object()["list"] as? [Object] else { throw Failure.malformed }
                    if let frame = try window.accept(rows) {
                        self.publishSnapshot(["id": id, "snapshot": frame])
                    }
                    // Start the interval after completion: slow reads never overlap.
                    try await Task.sleep(for: .seconds(15))
                }
            } catch {
                guard let self, !Task.isCancelled, self.observations[id]?.token == token else { return }
                self.observations.removeValue(forKey: id)
                guard (try? self.check()) != nil else { return }
                self.publishSnapshot(["id": id, "error": (error as? Failure)?.reason ?? "cloud network unavailable"])
            }
        }
        observations[id] = Observation(token: token, task: task)
    }
}
#endif
