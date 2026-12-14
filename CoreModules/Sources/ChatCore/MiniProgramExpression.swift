import Foundation

/// WXML bindings and a deliberately small, side-effect-free subset of WXS.
/// Produce data for the page tree walker, not JS source. No eval, application
/// methods, ambient objects, assignments, dynamic imports or unbounded loops.
struct MiniProgramExpression {
    typealias Tree = [Any]
    typealias Exports = [String: Tree]
    typealias Modules = [String: Exports]
    private enum Invalid: Error { case syntax }
    private struct Token {
        enum Kind { case name, string, number, symbol, end }
        let kind: Kind
        let text: String
        init(_ kind: Kind, _ text: String) {
            self.kind = kind
            self.text = text
        }
    }

    private let tokens: [Token]
    private let modules: Modules
    private var pos = 0
    private var depth = 0
    private var variables: Set<String>?
    // WXS references resolve to a closed table of earlier definitions.
    // Auxiliary entries use unspellable keys, never ambient JS properties.
    private var locals = Exports()
    private var linked: [String: (String, Exports)] = [:]
    private var aliases: [String: (String, Exports)] = [:]
    private var current: Token { tokens[pos] }
    private static let blocked: Set<String> = [
        "__proto__", "constructor", "prototype", "globalThis", "window", "document", "eval", "this",
        "Function", "WeixinJSBridge", "require", "import", "exports", "module", "new", "arguments",
    ]
    static func validName(_ name: String) -> Bool {
        !blocked.contains(name)
            && name.range(of: #"^[a-zA-Z_$][a-zA-Z0-9_$]{0,79}$"#, options: .regularExpression) != nil
    }

    private init(_ src: String, modules: Modules = [:], file: Bool = false) throws {
        self.modules = modules
        let bytes = Array(src.utf8)
        guard bytes.count <= (file ? 32_768 : 4096) else { throw Invalid.syntax }
        var list = [Token]()
        var i = 0
        func digit(_ b: UInt8) -> Bool { (48...57).contains(b) }
        func letter(_ b: UInt8) -> Bool { b == 36 || b == 95 || (65...90).contains(b) || (97...122).contains(b) }
        func at(_ j: Int) -> UInt8 { j < bytes.count ? bytes[j] : 0 }
        func part(_ j: Int) -> String { String(decoding: bytes[j..<i], as: UTF8.self) }
        while i < bytes.count {
            guard list.count < (file ? 2048 : 160) else { throw Invalid.syntax }
            let start = i
            let c = bytes[i]
            i += 1
            if [9, 10, 13, 32].contains(c) { continue }
            if file, c == 47, at(i) == 47 {
                while i < bytes.count && ![10, 13].contains(at(i)) { i += 1 }
            } else if file, c == 47, at(i) == 42 {
                i += 1
                while i + 1 < bytes.count && !(at(i) == 42 && at(i + 1) == 47) { i += 1 }
                guard i + 1 < bytes.count else { throw Invalid.syntax }
                i += 2
            } else if letter(c) {
                while letter(at(i)) || digit(at(i)) { i += 1 }
                list.append(Token(.name, part(start)))
            } else if digit(c) || (c == 46 && digit(at(i))) {
                while digit(at(i)) { i += 1 }
                if c != 46, at(i) == 46 {
                    i += 1
                    while digit(at(i)) { i += 1 }
                }
                if at(i) == 69 || at(i) == 101 {
                    i += 1
                    if at(i) == 43 || at(i) == 45 { i += 1 }
                    guard digit(at(i)) else { throw Invalid.syntax }
                    while digit(at(i)) { i += 1 }
                }
                let word = part(start)
                guard word.utf8.count <= 40, Double(word)?.isFinite == true else { throw Invalid.syntax }
                list.append(Token(.number, word))
            } else if c == 34 || c == 39 {
                var value = [UInt8]()
                while i < bytes.count && at(i) != c {
                    let next = at(i)
                    i += 1
                    if next == 92 {
                        let escaped = at(i)
                        i += 1
                        switch escaped {
                        case 34, 39, 47, 92: value.append(escaped)
                        case 110: value.append(10)
                        case 116: value.append(9)
                        case 114: value.append(13)
                        case 117:
                            guard i + 4 <= bytes.count,
                                let raw = UInt32(String(decoding: bytes[i..<i + 4], as: UTF8.self), radix: 16),
                                let scalar = UnicodeScalar(raw)
                            else { throw Invalid.syntax }
                            value.append(contentsOf: String(scalar).utf8)
                            i += 4
                        default: throw Invalid.syntax
                        }
                    } else {
                        guard next >= 32 else { throw Invalid.syntax }
                        value.append(next)
                    }
                }
                guard i < bytes.count else { throw Invalid.syntax }
                i += 1
                list.append(Token(.string, String(decoding: value, as: UTF8.self)))
            } else {
                let ops = ["===", "!==", "...", "!=", "==", ">=", "<=", "&&", "||", "??", "?."]
                if let op = ops.first(where: { bytes[start...].starts(with: $0.utf8) }) {
                    i = start + op.utf8.count
                    list.append(Token(.symbol, op))
                } else {
                    guard "!?+-*/%><:()[].{},=;".utf8.contains(c) else { throw Invalid.syntax }
                    list.append(Token(.symbol, part(start)))
                }
            }
        }
        tokens = list + [Token(.end, "")]
    }

    private mutating func take(_ word: String) -> Bool {
        guard current.kind == .symbol || current.kind == .name, current.text == word else { return false }
        pos += 1
        return true
    }
    private mutating func require(_ word: String) throws {
        guard take(word) else { throw Invalid.syntax }
    }
    private mutating func name() throws -> String {
        let t = current
        guard t.kind == .name, Self.validName(t.text) else { throw Invalid.syntax }
        pos += 1
        return t.text
    }
    private static let precedence: [String: Int] = [
        "||": 1, "??": 1, "&&": 2, "===": 3, "!==": 3, "==": 3, "!=": 3,
        "<": 4, ">": 4, "<=": 4, ">=": 4, "+": 5, "-": 5, "*": 6, "/": 6, "%": 6,
    ]

    private mutating func object(closing: Bool) throws -> Tree {
        var items = [Tree]()
        while current.kind != .end && !(current.kind == .symbol && current.text == "}") {
            guard items.count < 48 else { throw Invalid.syntax }
            if take("...") {
                items.append([NSNull(), try expression()])
            } else {
                let key: String
                if current.kind == .string {
                    key = current.text
                    guard Self.validName(key) else { throw Invalid.syntax }
                    pos += 1
                } else {
                    key = try name()
                }
                if take(":") {
                    items.append([key, try expression()])
                } else {
                    guard variables?.contains(key) ?? true else { throw Invalid.syntax }
                    items.append([key, ["get", key]])
                }
            }
            if !take(",") { break }
        }
        if closing { try require("}") }
        return ["object", items]
    }

    private mutating func arguments() throws -> [Tree] {
        try require("(")
        var args = [Tree]()
        while !take(")") {
            guard args.count < 12 else { throw Invalid.syntax }
            args.append(try expression())
            if !take(",") { try require(")"); break }
        }
        return args
    }

    private static let helpers: Set<String> = [
        "parseFloat", "parseInt", "Number", "String", "Boolean", "isNaN", "isFinite",
    ]
    private static let math: Set<String> = ["round", "floor", "ceil", "abs", "min", "max", "pow", "sqrt", "trunc"]
    private static let valueMethods: Set<String> = [
        "toFixed", "charAt", "indexOf", "lastIndexOf", "substring", "substr", "slice", "toLowerCase", "toUpperCase",
        "trim", "split", "join", "includes", "startsWith", "endsWith", "replace", "toString",
    ]

    private mutating func expression(_ minimum: Int = 0) throws -> Tree {
        guard depth < 24 else { throw Invalid.syntax }
        depth += 1
        defer { depth -= 1 }
        let token = current
        var result: Tree
        if take("!") || take("-") || take("+") || take("typeof") {
            result = ["unary", token.text, try expression(7)]
        } else if take("(") {
            result = try expression()
            try require(")")
        } else if take("[") {
            var items = [Tree]()
            while !take("]") {
                let spread = take("...")
                items.append([spread, try expression()])
                if !take(",") { try require("]"); break }
            }
            result = ["array", items]
        } else if take("{") {
            result = try object(closing: true)
        } else if token.kind == .number, let value = Double(token.text) {
            result = ["k", value]
            pos += 1
        } else if token.kind == .string {
            result = ["k", token.text]
            pos += 1
        } else if take("true") {
            result = ["k", true]
        } else if take("false") {
            result = ["k", false]
        } else if take("null") {
            result = ["k", NSNull()]
        } else if take("undefined") {
            result = ["undefined"]
        } else {
            let id = try name()
            if let table = aliases[id] ?? modules[id].map({ (id, $0) }) {
                try require(".")
                let field = try name()
                guard let entry = table.1[field] else { throw Invalid.syntax }
                if entry.first as? String == "fn" {
                    result = ["call", table.0, field, try arguments()]
                } else {
                    result = ["constant", table.0, field]
                }
            } else if let scope = variables, !scope.contains(id) {
                if let local = locals[id] {
                    result = local.first as? String == "fn" ? ["localCall", id, try arguments()] : ["local", id]
                } else if id == "Math" {
                    try require(".")
                    let op = try name()
                    guard Self.math.contains(op) else { throw Invalid.syntax }
                    result = ["builtin", op, try arguments()]
                } else {
                    guard Self.helpers.contains(id) else { throw Invalid.syntax }
                    result = ["builtin", id, try arguments()]
                }
            } else {
                result = ["get", id]
            }
        }
        var count = 0
        while current.kind == .symbol {
            count += 1
            guard count < 32 else { throw Invalid.syntax }
            if take(".") || take("?.") {
                let field = try name()
                if variables != nil, current.kind == .symbol, current.text == "(" {
                    guard Self.valueMethods.contains(field) else { throw Invalid.syntax }
                    result = ["method", result, field, try arguments()]
                } else {
                    result = ["at", result, ["k", field]]
                }
            } else if take("[") {
                if current.kind == .string && Self.blocked.contains(current.text) { throw Invalid.syntax }
                result = ["at", result, try expression()]
                try require("]")
            } else if let level = Self.precedence[current.text], level >= minimum {
                let op = current.text
                pos += 1
                result = [op, result, try expression(level + 1)]
            } else {
                break
            }
        }
        if minimum == 0, take("?") {
            let yes = try expression()
            try require(":")
            result = ["?", result, yes, try expression()]
        }
        return result
    }

    /// Locate the outer mustache without misreading strings or an object
    /// literal's closing brace as a template delimiter.
    static func end(_ bytes: [UInt8], start: Int) -> Int? {
        var i = start + 2
        var braces = 0
        var quote: UInt8 = 0
        while i + 1 < bytes.count && i - start <= 4096 {
            let c = bytes[i]
            if quote != 0 {
                if c == quote { quote = 0 } else if c == 92 { i += 1 }
            } else if c == 34 || c == 39 {
                quote = c
            } else if c == 123 {
                braces += 1
            } else if c == 125 {
                if braces == 0 { return bytes[i + 1] == 125 ? i : nil }
                braces -= 1
            }
            i += 1
        }
        return nil
    }

    static func binding(_ input: String, data: Bool, modules: Modules) throws -> Tree? {
        guard input.utf8.count <= 16_384 else { throw Invalid.syntax }
        if !input.contains("{{") && !input.contains("}}") { return nil }
        let bytes = Array(input.utf8)
        var parts = [Tree]()
        var start = 0
        var i = 0
        while i + 1 < bytes.count {
            if bytes[i] == 125 && bytes[i + 1] == 125 { throw Invalid.syntax }
            if bytes[i] != 123 || bytes[i + 1] != 123 {
                i += 1
                continue
            }
            guard let stop = end(bytes, start: i), parts.count < 128 else { throw Invalid.syntax }
            if i > start { parts.append(["k", String(decoding: bytes[start..<i], as: UTF8.self)]) }
            let source = String(decoding: bytes[(i + 2)..<stop], as: UTF8.self)
            var reader = try Self(source, modules: modules)
            let tree: Tree
            if data
                && (reader.current.text == "..."
                    || (reader.tokens.count > 1 && [":", ","].contains(reader.tokens[1].text)))
            {
                tree = try reader.object(closing: false)
            } else {
                tree = try reader.expression()
            }
            guard reader.current.kind == .end else { throw Invalid.syntax }
            parts.append(tree)
            start = stop + 2
            i = start
        }
        guard !parts.isEmpty else { throw Invalid.syntax }
        if start < bytes.count { parts.append(["k", String(decoding: bytes[start...], as: UTF8.self)]) }
        return parts.count == 1 ? parts[0] : ["concat", parts]
    }

    private mutating func function() throws -> Tree {
        try require("(")
        var parameters = [String]()
        if !take(")") {
            repeat {
                let id = try name()
                guard parameters.count < 12, !parameters.contains(id) else { throw Invalid.syntax }
                parameters.append(id)
            } while take(",")
            try require(")")
        }
        try require("{")
        variables = Set(parameters)
        defer { variables = [] }
        var bindings = [Tree]()
        while take("var") || take("const") || take("let") {
            repeat {
                let id = try name()
                guard bindings.count < 24, variables?.contains(id) == false, aliases[id] == nil else {
                    throw Invalid.syntax
                }
                try require("=")
                bindings.append([id, try expression()])
                variables?.insert(id)
            } while take(",")
            _ = take(";")
        }
        let body = try returning(0)
        try require("}")
        let evaluated: Tree = bindings.isEmpty ? body : ["let", bindings, body]
        return ["fn", parameters, evaluated]
    }

    // Accept side-effect-free early returns, not arbitrary statements/loops.
    private mutating func returning(_ level: Int) throws -> Tree {
        guard level <= 12 else { throw Invalid.syntax }
        if take("if") {
            try require("(")
            let test = try expression()
            try require(")")
            let grouped = take("{")
            let yes = try returning(level + 1)
            if grouped { try require("}") }
            let alt = take("else") && take("{")
            let no = try returning(level + 1)
            if alt { try require("}") }
            return ["?", test, yes, no]
        }
        try require("return")
        let result = try expression()
        _ = take(";")
        return result
    }

    /// Bind static dependency names before an asset loader ever sees them.
    /// Standalone parsing never follows require() or evaluates the file.
    static func imports(_ source: String) throws -> Set<String> {
        let reader = try Self(source, file: true)
        var files = Set<String>()
        for (i, t) in reader.tokens.enumerated() where t.kind == .name && t.text == "require" {
            guard i + 3 < reader.tokens.count, reader.tokens[i + 1].text == "(", reader.tokens[i + 2].kind == .string,
                reader.tokens[i + 3].text == ")"
            else { throw Invalid.syntax }
            let path = reader.tokens[i + 2].text
            guard path.hasSuffix(".wxs"), path.hasPrefix("./") || path.hasPrefix("../") || path.hasPrefix("/") else {
                throw Invalid.syntax
            }
            files.insert(path)
            guard files.count <= 12 else { throw Invalid.syntax }
        }
        return files
    }

    private mutating func exports() throws -> Exports {
        var result = Exports()
        variables = []
        func put(_ key: String, _ value: Tree, in table: inout Exports) throws {
            guard table.count < 48, table[key] == nil else { throw Invalid.syntax }
            table[key] = value
        }
        while current.kind != .end {
            if take("function") {
                let id = try name()
                guard aliases[id] == nil else { throw Invalid.syntax }
                let fn = try function()
                try put(id, fn, in: &locals)
            } else if take("var") || take("const") || take("let") {
                repeat {
                    let id = try name()
                    guard aliases[id] == nil, locals[id] == nil else { throw Invalid.syntax }
                    try require("=")
                    if take("require") {
                        try require("(")
                        guard current.kind == .string, let table = linked[current.text] else { throw Invalid.syntax }
                        aliases[id] = table
                        pos += 1
                        try require(")")
                    } else {
                        let value = try take("function") ? function() : expression()
                        try put(id, value, in: &locals)
                    }
                } while take(",")
            } else {
                if take("module") { try require(".") }
                try require("exports")
                if take(".") {
                    let key = try name()
                    try require("=")
                    try put(key, try exportedValue(locals), in: &result)
                } else {
                    try require("=")
                    try require("{")
                    guard result.isEmpty else { throw Invalid.syntax }
                    while !take("}") {
                        let id: String
                        if current.kind == .string && Self.validName(current.text) {
                            id = current.text
                            pos += 1
                        } else {
                            id = try name()
                        }
                        if take(":") {
                            try put(id, try exportedValue(locals), in: &result)
                        } else if let value = locals[id] {
                            try put(id, value, in: &result)
                        } else {
                            throw Invalid.syntax
                        }
                        if !take(",") {
                            try require("}")
                            break
                        }
                    }
                }
            }
            _ = take(";")
        }
        guard !result.isEmpty else { throw Invalid.syntax }
        for (key, value) in locals { result["#" + key] = value }
        return result
    }
    private mutating func exportedValue(_ locals: Exports) throws -> Tree {
        if take("function") { return try function() }
        if current.kind == .name, let value = locals[current.text] {
            pos += 1
            return value
        }
        return try expression()
    }

    static func pureModule(_ source: String, dependencies: [String: (String, Exports)] = [:]) throws -> Exports {
        var reader = try Self(source, file: true)
        reader.linked = dependencies
        return try reader.exports()
    }

    static func compile(_ nodes: [[String: Any]], modules: Modules = [:]) throws -> [[String: Any]] {
        try nodes.map { raw in
            var node = raw
            if let text = node["text"] as? String {
                node["expr"] = try binding(text, data: false, modules: modules)
            } else {
                let attrs = node["attr"] as? [String: String] ?? [:]
                let template = node["tag"] as? String == "template"
                var expressions: [String: Tree] = [:]
                for (k, v) in attrs {
                    expressions[k] = try binding(v, data: template && k == "data", modules: modules)
                }
                if !expressions.isEmpty { node["expr"] = expressions }
                node["children"] = try compile(node["children"] as? [[String: Any]] ?? [], modules: modules)
            }
            return node
        }
    }
}
