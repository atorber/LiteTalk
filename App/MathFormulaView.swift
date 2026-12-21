import Foundation
import SwiftUI

indirect enum MathNode: Equatable {
    case text(String, italic: Bool)
    case number(String)
    case op(String)
    case row([MathNode])
    case fraction(MathNode, MathNode)
    case sqrt(index: MathNode?, body: MathNode)
    case script(base: MathNode, sup: MathNode?, sub: MathNode?)
    case bigOp(symbol: String, lower: MathNode?, upper: MathNode?)
    case accent(kind: String, body: MathNode)
    case styled(style: String, body: MathNode)
    case delimited(left: String, right: String, body: MathNode)
    case matrix(rows: [[MathNode]], style: String)
}

enum MathParser {
    private static let symbols: [String: String] = [
        "alpha": "α", "beta": "β", "gamma": "γ", "delta": "δ", "epsilon": "ϵ",
        "varepsilon": "ε", "zeta": "ζ", "eta": "η", "theta": "θ", "vartheta": "ϑ",
        "iota": "ι", "kappa": "κ", "lambda": "λ", "mu": "μ", "nu": "ν",
        "xi": "ξ", "pi": "π", "varpi": "ϖ", "rho": "ρ", "varrho": "ϱ",
        "sigma": "σ", "varsigma": "ς", "tau": "τ", "upsilon": "υ", "phi": "ϕ",
        "varphi": "φ", "chi": "χ", "psi": "ψ", "omega": "ω",
        "Gamma": "Γ", "Delta": "Δ", "Theta": "Θ", "Lambda": "Λ", "Xi": "Ξ",
        "Pi": "Π", "Sigma": "Σ", "Upsilon": "Υ", "Phi": "Φ", "Psi": "Ψ", "Omega": "Ω",
        "pm": "±", "mp": "∓", "times": "×", "div": "÷", "cdot": "·", "ast": "∗",
        "star": "⋆", "circ": "∘", "bullet": "•", "oplus": "⊕", "otimes": "⊗",
        "le": "≤", "leq": "≤", "ge": "≥", "geq": "≥", "ne": "≠", "neq": "≠",
        "approx": "≈", "equiv": "≡", "sim": "∼", "simeq": "≃", "cong": "≅", "propto": "∝",
        "ll": "≪", "gg": "≫", "infty": "∞", "partial": "∂", "nabla": "∇",
        "to": "→", "rightarrow": "→", "leftarrow": "←", "leftrightarrow": "↔",
        "Rightarrow": "⇒", "Leftarrow": "⇐", "Leftrightarrow": "⇔", "iff": "⟺",
        "implies": "⟹", "mapsto": "↦", "forall": "∀", "exists": "∃", "nexists": "∄",
        "in": "∈", "notin": "∉", "ni": "∋", "subset": "⊂", "subseteq": "⊆",
        "supset": "⊃", "supseteq": "⊇", "cup": "∪", "cap": "∩", "emptyset": "∅",
        "varnothing": "∅", "land": "∧", "lor": "∨", "neg": "¬", "lnot": "¬",
        "therefore": "∴", "because": "∵", "dots": "…", "ldots": "…", "cdots": "⋯",
        "vdots": "⋮", "ddots": "⋱", "angle": "∠", "perp": "⊥", "parallel": "∥",
        "degree": "°", "prime": "′", "ell": "ℓ", "hbar": "ℏ", "Re": "ℜ", "Im": "ℑ",
        "aleph": "ℵ", "quad": "  ", "qquad": "    ", ",": " ", ";": " ", ":": " ", "!": "",
        "%": "%", "{": "{", "}": "}", "&": "&", "#": "#", "_": "_", "$": "$",
    ]

    private static let bigOps: [String: String] = [
        "sum": "∑", "prod": "∏", "coprod": "∐",
        "int": "∫", "iint": "∬", "iiint": "∭", "oint": "∮",
        "bigcup": "⋃", "bigcap": "⋂", "bigoplus": "⨁", "bigotimes": "⨂",
    ]

    private static let functions: Set<String> = [
        "sin", "cos", "tan", "cot", "sec", "csc", "arcsin", "arccos", "arctan",
        "sinh", "cosh", "tanh", "log", "ln", "lg", "exp", "lim", "limsup", "liminf",
        "max", "min", "sup", "inf", "det", "dim", "gcd", "arg", "mod", "bmod", "pmod",
        "ker", "deg", "hom", "Pr",
    ]

    static let maxInputCharacters = 4096
    static let maxRecursionDepth = 32
    private static let maxMatrixCells = 128

    private final class ASTCache: @unchecked Sendable {
        private let lock = NSLock()
        private var storage: [String: MathNode] = [:]
        private var order: [String] = []
        private let capacity = 256

        func get(_ key: String) -> MathNode? {
            lock.lock()
            defer { lock.unlock() }
            return storage[key]
        }

        func set(_ key: String, value: MathNode) {
            lock.lock()
            defer { lock.unlock() }
            if storage[key] == nil {
                if order.count >= capacity {
                    let evicted = order.removeFirst()
                    storage.removeValue(forKey: evicted)
                }
                order.append(key)
            }
            storage[key] = value
        }
    }

    private static let astCache = ASTCache()

    static func parse(_ source: String) -> MathNode {
        let trimmed = source.trimmingCharacters(in: .whitespacesAndNewlines)
        let bounded = trimmed.count > maxInputCharacters
            ? String(trimmed.prefix(maxInputCharacters))
            : trimmed
        if let cached = astCache.get(bounded) {
            return cached
        }
        var scanner = Scanner(bounded, depth: 0)
        let node = scanner.parseSequence(stopAt: nil)
        astCache.set(bounded, value: node)
        return node
    }

    private struct Scanner {
        let chars: [Character]
        var index: Int = 0
        var depth: Int = 0

        init(_ source: String, depth: Int = 0) {
            self.chars = Array(source.trimmingCharacters(in: .whitespacesAndNewlines))
            self.depth = depth
        }

        var isAtEnd: Bool { index >= chars.count }
        var current: Character? { isAtEnd ? nil : chars[index] }

        mutating func skipSpaces() {
            while let c = current, c.isWhitespace { index += 1 }
        }

        mutating func startsWith(_ s: String) -> Bool {
            let arr = Array(s)
            guard index + arr.count <= chars.count else { return false }
            return Array(chars[index..<(index + arr.count)]) == arr
        }

        mutating func parseSequence(stopAt: String?) -> MathNode {
            var nodes: [MathNode] = []
            while !isAtEnd {
                skipSpaces()
                if isAtEnd {
                    break
                }
                if let stopAt, startsWith(stopAt) {
                    break
                }
                if stopAt == "}", current == "}" {
                    break
                }
                if stopAt == "]", current == "]" {
                    break
                }
                if current == "{" {
                    nodes.append(parseBracedGroup())
                    continue
                }
                if current == "}" {
                    index += 1
                    continue
                }
                nodes.append(parseScriptable())
            }
            return nodes.count == 1 ? nodes[0] : .row(nodes)
        }

        mutating func parseBracedGroup() -> MathNode {
            skipSpaces()
            guard current == "{" else { return parseAtom() }
            guard depth < MathParser.maxRecursionDepth else {
                return .text(parseRawBracedText(), italic: false)
            }
            index += 1
            depth += 1
            let inner = parseSequence(stopAt: "}")
            depth -= 1
            skipSpaces()
            if current == "}" { index += 1 }
            return inner
        }

        mutating func parseBracketArg() -> MathNode? {
            skipSpaces()
            guard current == "[" else { return nil }
            guard depth < MathParser.maxRecursionDepth else {
                index += 1
                var raw = ""
                while let c = current, c != "]" {
                    raw.append(c)
                    index += 1
                }
                if current == "]" { index += 1 }
                return .text(raw, italic: false)
            }
            index += 1
            depth += 1
            let inner = parseSequence(stopAt: "]")
            depth -= 1
            skipSpaces()
            if current == "]" { index += 1 }
            return inner
        }

        mutating func parseScriptable() -> MathNode {
            var base = parseAtom()
            var sup: MathNode?
            var sub: MathNode?
            while true {
                skipSpaces()
                guard depth < MathParser.maxRecursionDepth else { break }
                if current == "^", sup == nil {
                    index += 1
                    depth += 1
                    sup = parseBracedGroup()
                    depth -= 1
                } else if current == "_", sub == nil {
                    index += 1
                    depth += 1
                    sub = parseBracedGroup()
                    depth -= 1
                } else {
                    break
                }
            }
            if sup != nil || sub != nil {
                if case .op(let sym) = base, bigOps.values.contains(sym) {
                    return .bigOp(symbol: sym, lower: sub, upper: sup)
                }
                if case .text(let fn, false) = base, fn == "lim" {
                    return .bigOp(symbol: "lim", lower: sub, upper: sup)
                }
                base = .script(base: base, sup: sup, sub: sub)
            }
            return base
        }

        mutating func parseAtom() -> MathNode {
            skipSpaces()
            guard let ch = current else { return .text("", italic: false) }
            if ch == "{" {
                return parseBracedGroup()
            }
            if ch == "\\" {
                return parseCommand()
            }
            if ch.isNumber {
                var num = ""
                while let c = current, c.isNumber || c == "." {
                    num.append(c)
                    index += 1
                }
                return .number(num)
            }
            if ch.isLetter {
                index += 1
                return .text(String(ch), italic: true)
            }
            index += 1
            if "+-=<>*/|!,:;()[]".contains(ch) {
                return .op(String(ch))
            }
            return .text(String(ch), italic: false)
        }

        mutating func parseRawBracedText() -> String {
            skipSpaces()
            guard current == "{" else { return "" }
            index += 1
            var out = ""
            var depth = 1
            while let c = current {
                index += 1
                if c == "{" { depth += 1 }
                else if c == "}" {
                    depth -= 1
                    if depth == 0 { break }
                }
                out.append(c)
            }
            return out
        }

        mutating func parseCommand() -> MathNode {
            index += 1 // skip '\'
            guard let first = current else { return .text("\\", italic: false) }
            if !first.isLetter {
                index += 1
                if first == "\\" { return .text("\n", italic: false) }
                if first == "(" || first == "[" { return .op(String(first)) }
                if first == ")" || first == "]" { return .op(String(first)) }
                return .op(symbols[String(first)] ?? String(first))
            }
            var cmd = ""
            while let c = current, c.isLetter {
                cmd.append(c)
                index += 1
            }
            guard depth < MathParser.maxRecursionDepth else {
                return .text("\\" + cmd, italic: false)
            }
            switch cmd {
            case "frac", "dfrac", "tfrac":
                depth += 1
                let num = parseBracedGroup()
                let den = parseBracedGroup()
                depth -= 1
                return .fraction(num, den)
            case "sqrt":
                depth += 1
                let idx = parseBracketArg()
                let body = parseBracedGroup()
                depth -= 1
                return .sqrt(index: idx, body: body)
            case "left":
                skipSpaces()
                let leftDelim = readDelimiter()
                depth += 1
                let body = parseSequence(stopAt: "\\right")
                depth -= 1
                var rightDelim = ""
                skipSpaces()
                if startsWith("\\right") {
                    index += 6
                    skipSpaces()
                    rightDelim = readDelimiter()
                }
                return .delimited(left: leftDelim, right: rightDelim, body: body)
            case "begin":
                let env = parseRawBracedText()
                return parseEnvironment(env)
            case "vec", "hat", "bar", "tilde", "overline", "underline":
                depth += 1
                let inner = parseBracedGroup()
                depth -= 1
                return .accent(kind: cmd, body: inner)
            case "text", "textrm":
                return .text(parseRawBracedText(), italic: false)
            case "mathrm", "mathbf", "boldsymbol", "mathbb", "mathcal", "mathsf", "mathtt":
                depth += 1
                let inner = parseBracedGroup()
                depth -= 1
                return .styled(style: cmd, body: inner)
            default:
                if let big = bigOps[cmd] {
                    return .op(big)
                }
                if functions.contains(cmd) {
                    return .text(cmd, italic: false)
                }
                if let sym = symbols[cmd] {
                    return .op(sym)
                }
                return .text(cmd, italic: false)
            }
        }

        mutating func readDelimiter() -> String {
            guard let c = current else { return "" }
            if c == "." { index += 1; return "" }
            if c == "\\" {
                index += 1
                if let next = current {
                    index += 1
                    if next == "{" { return "{" }
                    if next == "}" { return "}" }
                    return String(next)
                }
                return ""
            }
            index += 1
            return String(c)
        }

        mutating func parseEnvironment(_ env: String) -> MathNode {
            let endTag = "\\end{\(env)}"
            var raw = ""
            while !isAtEnd && !startsWith(endTag) {
                raw.append(chars[index])
                index += 1
            }
            if startsWith(endTag) {
                index += endTag.count
            }
            guard depth < MathParser.maxRecursionDepth else {
                return .text(raw, italic: false)
            }
            let childDepth = depth + 1
            var remainingCells = MathParser.maxMatrixCells
            let rowStrings = raw.components(separatedBy: "\\\\")
            let rows: [[MathNode]] = rowStrings.compactMap { rowStr in
                guard remainingCells > 0 else { return nil }
                let trimmed = rowStr.trimmingCharacters(in: .whitespacesAndNewlines)
                if trimmed.isEmpty { return nil }
                let parts = trimmed.components(separatedBy: "&").prefix(remainingCells)
                remainingCells -= parts.count
                return parts.map { cellText in
                    var cellScanner = Scanner(cellText, depth: childDepth)
                    return cellScanner.parseSequence(stopAt: nil)
                }
            }
            return .matrix(rows: rows, style: env)
        }
    }
}

struct MathFormulaView: View {
    let latex: String
    var displayMode: Bool = false
    var fontSize: CGFloat = 16

    var body: some View {
        let ast = MathParser.parse(latex)
        Group {
            if displayMode {
                ScrollView(.horizontal, showsIndicators: false) {
                    MathNodeView(node: ast, fontSize: fontSize + 1, displayMode: true)
                        .padding(.vertical, 4)
                        .padding(.horizontal, 6)
                }
                .frame(maxWidth: .infinity, alignment: .center)
            } else {
                MathNodeView(node: ast, fontSize: fontSize, displayMode: false)
            }
        }
        .contextMenu {
            Button {
                ChatClipboard.copy(latex)
            } label: {
                Label("复制 LaTeX 公式", systemImage: "doc.on.document")
            }
        }
    }
}

private struct MathNodeView: View {
    private static let maxRenderDepth = 36
    let node: MathNode
    let fontSize: CGFloat
    let displayMode: Bool
    var depth: Int = 0

    var body: some View {
        if depth >= Self.maxRenderDepth {
            Text(verbatim: "…")
                .font(.system(size: fontSize, design: .serif))
        } else {
            nodeContent
        }
    }

    @ViewBuilder
    private var nodeContent: some View {
        let nextDepth = depth + 1
        switch node {
        case .text(let str, let italic):
            Text(verbatim: str)
                .font(.system(size: fontSize, design: .serif))
                .italic(italic)
        case .number(let num):
            Text(verbatim: num)
                .font(.system(size: fontSize, design: .serif))
        case .op(let sym):
            Text(verbatim: "=\u{2260}\u{2264}\u{2265}\u{2248}\u{2261}+-×÷→⇒⇔∈⊂".contains(sym) ? " \(sym) " : sym)
                .font(.system(size: fontSize, design: .serif))
        case .row(let items):
            HStack(alignment: .center, spacing: 1.5) {
                ForEach(Array(items.enumerated()), id: \.offset) { _, child in
                    MathNodeView(node: child, fontSize: fontSize, displayMode: displayMode, depth: nextDepth)
                }
            }
        case .fraction(let num, let den):
            VStack(spacing: 2) {
                MathNodeView(node: num, fontSize: max(11, fontSize * 0.84), displayMode: false, depth: nextDepth)
                Rectangle()
                    .frame(height: 1)
                    .foregroundStyle(.primary.opacity(0.85))
                MathNodeView(node: den, fontSize: max(11, fontSize * 0.84), displayMode: false, depth: nextDepth)
            }
            .fixedSize()
        case .sqrt(let idx, let body):
            HStack(alignment: .center, spacing: 1) {
                if let idx {
                    MathNodeView(node: idx, fontSize: max(9, fontSize * 0.58), displayMode: false, depth: nextDepth)
                        .offset(y: -fontSize * 0.28)
                }
                Text(verbatim: "√")
                    .font(.system(size: fontSize * 1.18, weight: .light, design: .serif))
                VStack(spacing: 1) {
                    Rectangle()
                        .frame(height: 1)
                        .foregroundStyle(.primary.opacity(0.85))
                    MathNodeView(node: body, fontSize: fontSize, displayMode: false, depth: nextDepth)
                        .padding(.horizontal, 2)
                }
                .fixedSize()
            }
        case .script(let base, let sup, let sub):
            HStack(alignment: .center, spacing: 1) {
                MathNodeView(node: base, fontSize: fontSize, displayMode: displayMode, depth: nextDepth)
                VStack(alignment: .leading, spacing: 0) {
                    if let sup {
                        MathNodeView(node: sup, fontSize: max(9, fontSize * 0.68), displayMode: false, depth: nextDepth)
                            .offset(y: -fontSize * 0.18)
                    }
                    if let sub {
                        MathNodeView(node: sub, fontSize: max(9, fontSize * 0.68), displayMode: false, depth: nextDepth)
                            .offset(y: fontSize * 0.16)
                    }
                }
            }
        case .bigOp(let symbol, let lower, let upper):
            if displayMode {
                VStack(spacing: 1) {
                    if let upper {
                        MathNodeView(node: upper, fontSize: max(10, fontSize * 0.66), displayMode: false, depth: nextDepth)
                    }
                    Text(verbatim: symbol)
                        .font(.system(size: symbol == "lim" ? fontSize : fontSize * 1.45, design: .serif))
                    if let lower {
                        MathNodeView(node: lower, fontSize: max(10, fontSize * 0.66), displayMode: false, depth: nextDepth)
                    }
                }
            } else {
                HStack(alignment: .center, spacing: 1) {
                    Text(verbatim: symbol)
                        .font(.system(size: fontSize * 1.15, design: .serif))
                    VStack(alignment: .leading, spacing: 0) {
                        if let upper {
                            MathNodeView(node: upper, fontSize: max(9, fontSize * 0.62), displayMode: false, depth: nextDepth)
                        }
                        if let lower {
                            MathNodeView(node: lower, fontSize: max(9, fontSize * 0.62), displayMode: false, depth: nextDepth)
                        }
                    }
                }
            }
        case .accent(let kind, let body):
            VStack(spacing: 0) {
                if kind == "underline" {
                    MathNodeView(node: body, fontSize: fontSize, displayMode: displayMode, depth: nextDepth)
                    Rectangle().frame(height: 1).foregroundStyle(.primary.opacity(0.85))
                } else {
                    let mark = switch kind {
                    case "vec": "→"
                    case "hat": "ˆ"
                    case "tilde": "˜"
                    default: "¯"
                    }
                    if kind == "overline" {
                        Rectangle().frame(height: 1).foregroundStyle(.primary.opacity(0.85))
                    } else {
                        Text(verbatim: mark).font(.system(size: max(9, fontSize * 0.65)))
                    }
                    MathNodeView(node: body, fontSize: fontSize, displayMode: displayMode, depth: nextDepth)
                }
            }
            .fixedSize()
        case .styled(let style, let body):
            MathNodeView(node: body, fontSize: fontSize, displayMode: displayMode, depth: nextDepth)
                .fontWeight(style == "mathbf" || style == "boldsymbol" ? .bold : .regular)
        case .delimited(let left, let right, let body):
            HStack(alignment: .center, spacing: 2) {
                if !left.isEmpty {
                    Text(verbatim: left).font(.system(size: fontSize * 1.2, design: .serif))
                }
                MathNodeView(node: body, fontSize: fontSize, displayMode: displayMode, depth: nextDepth)
                if !right.isEmpty {
                    Text(verbatim: right).font(.system(size: fontSize * 1.2, design: .serif))
                }
            }
        case .matrix(let rows, let style):
            let delims: (String, String) = switch style {
            case "pmatrix": ("(", ")")
            case "bmatrix": ("[", "]")
            case "vmatrix": ("|", "|")
            case "Bmatrix": ("{", "}")
            case "cases": ("{", "")
            default: ("", "")
            }
            HStack(alignment: .center, spacing: 4) {
                if !delims.0.isEmpty {
                    Text(verbatim: delims.0).font(.system(size: fontSize * CGFloat(max(1, rows.count)) * 0.9, weight: .ultraLight, design: .serif))
                }
                VStack(alignment: style == "cases" || style == "aligned" ? .leading : .center, spacing: 4) {
                    ForEach(Array(rows.enumerated()), id: \.offset) { _, row in
                        HStack(spacing: 10) {
                            ForEach(Array(row.enumerated()), id: \.offset) { _, cell in
                                MathNodeView(node: cell, fontSize: max(12, fontSize * 0.92), displayMode: false, depth: nextDepth)
                            }
                        }
                    }
                }
                if !delims.1.isEmpty {
                    Text(verbatim: delims.1).font(.system(size: fontSize * CGFloat(max(1, rows.count)) * 0.9, weight: .ultraLight, design: .serif))
                }
            }
        }
    }
}
