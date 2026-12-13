import Foundation

/// Links source-only templates inside the current installed package. Relative
/// paths are normalized here, before any asset request. No file URL, plugin,
/// unrelated subpackage, remote source, or general-purpose WXS runtime.
@MainActor
final class MiniProgramTemplatePackage {
    typealias Nodes = [[String: Any]]
    struct Page {
        let tree: Nodes
        let units: [String: Any]
        let style: String
    }
    private enum Invalid: Error { case package }
    private let renderer: MiniProgramWebRenderer
    private let config: [String: Any]
    private let load: @MainActor (String) async -> String?
    private let roots: [String]
    private let independent: Bool
    private var loading = Set<String>()
    private var units = [String: [String: Any]]()
    private var seen = Set<String>()
    private var cache = [String: String]()
    private var total = 0, nodes = 0, links = 0, cssBytes = 0

    init(
        renderer: MiniProgramWebRenderer, config: [String: Any],
        load: @escaping @MainActor (String) async -> String?
    ) {
        self.renderer = renderer
        self.config = config
        self.load = load
        let packages = (config["subPackages"] ?? config["subpackages"]) as? [[String: Any]] ?? []
        func root(_ entry: [String: Any]) -> String {
            (entry["root"] as? String ?? "").trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        }
        roots = packages.map(root).filter { !$0.isEmpty }
        independent =
            !renderer.packageRoot.isEmpty
            && packages.contains {
                root($0) == renderer.packageRoot && $0["independent"] as? Bool == true
            }
    }

    private func resolve(_ raw: String, from owner: String, suffix: String) throws -> String {
        guard !raw.isEmpty, raw.utf8.count <= 512, !raw.hasPrefix("//"),
            raw.range(of: #"^[\p{L}\p{N}_@./-]+$"#, options: .regularExpression) != nil
        else { throw Invalid.package }
        var parts = raw.hasPrefix("/") ? [] : owner.split(separator: "/").dropLast().map(String.init)
        let path = raw.hasPrefix("/") ? String(raw.dropFirst()) : raw
        for part in path.split(separator: "/", omittingEmptySubsequences: false) {
            if part == "." { continue }
            if part == ".." {
                guard !parts.isEmpty else { throw Invalid.package }
                parts.removeLast()
            } else {
                guard !part.isEmpty, !part.hasPrefix("."), parts.count < 40 else { throw Invalid.package }
                parts.append(String(part))
            }
        }
        var candidate = parts.joined(separator: "/")
        guard !candidate.isEmpty, candidate.utf8.count <= 1024 else { throw Invalid.package }
        if !candidate.hasSuffix(suffix) { candidate += suffix }
        let root = renderer.packageRoot
        if independent && !candidate.hasPrefix(root + "/") { throw Invalid.package }
        if roots.contains(where: { $0 != root && candidate.hasPrefix($0 + "/") }) { throw Invalid.package }
        return "/" + candidate
    }

    private func read(_ path: String) async throws -> String? {
        if seen.contains(path) { return cache[path] }
        guard !Task.isCancelled, seen.count < 96 else { throw Invalid.package }
        seen.insert(path)
        guard let text = await load(path) else { return nil }
        total += text.utf8.count
        guard !Task.isCancelled, text.utf8.count <= 256 * 1024, total <= 1024 * 1024 else { throw Invalid.package }
        cache[path] = text
        return text
    }

    func page(_ source: String) async throws -> Page {
        guard renderer.valid, !source.isEmpty, source.utf8.count <= 256 * 1024 else { throw Invalid.package }
        let start = "/" + renderer.route + ".wxml"
        seen.insert(start)
        cache[start] = source
        total = source.utf8.count
        try await link(start)
        guard let tree = units[start]?["nodes"] as? Nodes, !tree.isEmpty else { throw Invalid.package }
        let global = independent ? "/" + renderer.packageRoot + "/app.wxss" : "/app.wxss"
        let base = try await style(global, chain: [])
        let local = try await style("/" + renderer.route + ".wxss", chain: [])
        units[start]?["nodes"] = []
        guard let data = try? JSONSerialization.data(withJSONObject: [tree, units] as [Any]),
            data.count <= 4 * 1024 * 1024
        else { throw Invalid.package }
        return Page(tree: tree, units: units, style: base + "\n" + local)
    }

    private func components(_ path: String) async throws -> [String: String] {
        var found = [String: String]()
        let base = String(path.dropFirst().dropLast(5))
        func merge(_ group: Any?) {
            guard let dictionary = group as? [String: Any] else { return }
            for source in [dictionary, dictionary["window"] as? [String: Any] ?? [:]] {
                for (tag, value) in source["usingComponents"] as? [String: Any] ?? [:] {
                    if let file = value as? String, !MiniProgramWXMLParser.tags.contains(tag),
                        !["template", "wxs", "include", "import", "slot", "mp-root", "constructor", "prototype"]
                            .contains(tag),
                        tag.range(of: #"^[a-z][a-zA-Z0-9-]{0,69}$"#, options: .regularExpression) != nil
                    {
                        found[tag] = file
                    }
                }
            }
        }
        if !independent {
            merge(config["global"])
            merge(config)
        }
        let pages = config["page"] as? [String: Any] ?? [:]
        merge(pages[base + ".html"] ?? pages[base])
        if let raw = try await read("/" + base + ".json"), !raw.isEmpty {
            let local = try JSONSerialization.jsonObject(with: Data(raw.utf8))
            guard local is [String: Any] else { throw Invalid.package }
            merge(local)
        }
        guard found.count <= 128 else { throw Invalid.package }
        return found
    }

    private func link(_ path: String) async throws {
        if units[path] != nil { return }
        guard loading.count < 10, loading.insert(path).inserted else { throw Invalid.package }
        defer { loading.remove(path) }
        guard let raw = try await read(path) else { throw Invalid.package }
        let tags = try await components(path)
        guard let parsed = MiniProgramWXMLParser(components: Set(tags.keys), package: true).parse(raw)
        else { throw Invalid.package }
        var modules = MiniProgramExpression.Modules()
        var templates = [String: Nodes]()
        var imports = [String]()
        var visible = Nodes()
        for item in parsed {
            let attr = item["attr"] as? [String: String] ?? [:]
            let children = item["children"] as? Nodes ?? []
            switch item["tag"] as? String {
            case "wxs":
                guard let name = attr["module"], MiniProgramExpression.validName(name),
                    modules.count < 16, modules[name] == nil
                else { throw Invalid.package }
                let body: String
                if let src = attr["src"] {
                    let ref = try resolve(src, from: path, suffix: ".wxs")
                    guard attr.count == 2, children.isEmpty, let text = try await read(ref) else {
                        throw Invalid.package
                    }
                    body = text
                } else {
                    guard attr.count == 1, children.count == 1, let text = children.first?["text"] as? String else {
                        throw Invalid.package
                    }
                    body = text
                }
                modules[name] = try MiniProgramExpression.pureModule(body)
            case "import":
                guard let src = attr["src"], attr.count == 1, children.isEmpty, imports.count < 32 else {
                    throw Invalid.package
                }
                let ref = try resolve(src, from: path, suffix: ".wxml")
                if !imports.contains(ref) {
                    try await link(ref)
                    imports.append(ref)
                }
            case "template" where attr["name"] != nil:
                guard let name = attr["name"], attr.count == 1, templates[name] == nil, templates.count < 128,
                    name.range(of: #"^[a-zA-Z_$][a-zA-Z0-9_$-]{0,79}$"#, options: .regularExpression) != nil,
                    !["__proto__", "constructor", "prototype"].contains(name)
                else { throw Invalid.package }
                templates[name] = children
            default: visible.append(item)
            }
        }
        func prepare(_ input: Nodes) async throws -> Nodes {
            let linked = try await references(input, path: path, tags: tags)
            return try MiniProgramExpression.compile(linked, modules: modules)
        }
        for (id, items) in templates { templates[id] = try await prepare(items) }
        let tree = try await prepare(visible)
        units[path] = [
            "nodes": tree, "templates": templates, "imports": imports, "modules": modules,
            "cssClass": "lt-component-" + String(units.count),
        ]
    }

    private func references(_ input: Nodes, path: String, tags: [String: String]) async throws -> Nodes {
        var result = Nodes()
        nodes += input.count
        guard nodes <= 8000 else { throw Invalid.package }
        for var item in input {
            guard let tag = item["tag"] as? String, let attr = item["attr"] as? [String: String] else {
                result.append(item)
                continue
            }
            let children = item["children"] as? Nodes ?? []
            if tag == "include" || tags[tag] != nil {
                links += 1
                guard links <= 512, let src = tag == "include" ? attr["src"] : tags[tag] else { throw Invalid.package }
                if tag == "include" && !children.isEmpty { throw Invalid.package }
                let ref = try resolve(src, from: path, suffix: ".wxml")
                try await link(ref)
                item["ref"] = ref
                if tag != "include", units[ref]?["style"] == nil {
                    let css = try await style(String(ref.dropLast(5)) + ".wxss", chain: [])
                    units[ref]?["style"] = css
                }
            } else if tag == "template" {
                guard attr["is"] != nil, attr["name"] == nil, children.isEmpty else { throw Invalid.package }
            }
            if !children.isEmpty { item["children"] = try await references(children, path: path, tags: tags) }
            result.append(item)
        }
        return result
    }

    private func style(_ path: String, chain: Set<String>) async throws -> String {
        guard !chain.contains(path), chain.count < 10 else { throw Invalid.package }
        guard let raw = try await read(path), !raw.isEmpty else { return "" }
        cssBytes += raw.utf8.count
        guard cssBytes <= 512 * 1024 else { throw Invalid.package }
        var source = raw.replacingOccurrences(of: #"(?s)/\*.*?\*/"#, with: "", options: .regularExpression)
        var prefix = ""
        let pattern = try NSRegularExpression(pattern: #"(?i)^\s*@import\s+['"]([^"'\r\n]{1,512})['"]\s*;"#)
        for _ in 0..<32 {
            let range = NSRange(source.startIndex..., in: source)
            guard let m = pattern.firstMatch(in: source, range: range),
                let file = Range(m.range(at: 1), in: source), let match = Range(m.range, in: source)
            else { break }
            let ref = try resolve(String(source[file]), from: path, suffix: ".wxss")
            prefix += try await style(ref, chain: chain.union([path])) + "\n"
            source.removeSubrange(match)
        }
        return prefix + MiniProgramWebRenderer.safeStyle(source)
    }
}
