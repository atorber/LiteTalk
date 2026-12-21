package dev.agentwechat.litetalk.richtext

/**
 * LaTeX-style math AST — a direct port of iOS MathNode.
 */
internal sealed interface MathNode {
    data class Text(val text: String, val italic: Boolean) : MathNode
    data class Number(val text: String) : MathNode
    data class Op(val symbol: String) : MathNode
    data class Row(val children: List<MathNode>) : MathNode
    data class Fraction(val numerator: MathNode, val denominator: MathNode) : MathNode
    data class Sqrt(val index: MathNode?, val body: MathNode) : MathNode
    data class Script(val base: MathNode, val sup: MathNode?, val sub: MathNode?) : MathNode
    data class BigOp(val symbol: String, val lower: MathNode?, val upper: MathNode?) : MathNode
    data class Accent(val kind: String, val body: MathNode) : MathNode
    data class Styled(val style: String, val body: MathNode) : MathNode
    data class Delimited(val left: String, val right: String, val body: MathNode) : MathNode
    data class Matrix(val rows: List<List<MathNode>>, val style: String) : MathNode
}

/**
 * Pure-Kotlin port of iOS MathParser. No platform dependency: safe to unit test
 * on the host JVM.
 */
internal object MathParser {

    private val symbols: Map<String, String> = mapOf(
        "alpha" to "α", "beta" to "β", "gamma" to "γ", "delta" to "δ", "epsilon" to "ϵ",
        "varepsilon" to "ε", "zeta" to "ζ", "eta" to "η", "theta" to "θ", "vartheta" to "ϑ",
        "iota" to "ι", "kappa" to "κ", "lambda" to "λ", "mu" to "μ", "nu" to "ν",
        "xi" to "ξ", "pi" to "π", "varpi" to "ϖ", "rho" to "ρ", "varrho" to "ϱ",
        "sigma" to "σ", "varsigma" to "ς", "tau" to "τ", "upsilon" to "υ", "phi" to "ϕ",
        "varphi" to "φ", "chi" to "χ", "psi" to "ψ", "omega" to "ω",
        "Gamma" to "Γ", "Delta" to "Δ", "Theta" to "Θ", "Lambda" to "Λ", "Xi" to "Ξ",
        "Pi" to "Π", "Sigma" to "Σ", "Upsilon" to "Υ", "Phi" to "Φ", "Psi" to "Ψ", "Omega" to "Ω",
        "pm" to "±", "mp" to "∓", "times" to "×", "div" to "÷", "cdot" to "·", "ast" to "∗",
        "star" to "⋆", "circ" to "∘", "bullet" to "•", "oplus" to "⊕", "otimes" to "⊗",
        "le" to "≤", "leq" to "≤", "ge" to "≥", "geq" to "≥", "ne" to "≠", "neq" to "≠",
        "approx" to "≈", "equiv" to "≡", "sim" to "∼", "simeq" to "≃", "cong" to "≅", "propto" to "∝",
        "ll" to "≪", "gg" to "≫", "infty" to "∞", "partial" to "∂", "nabla" to "∇",
        "to" to "→", "rightarrow" to "→", "leftarrow" to "←", "leftrightarrow" to "↔",
        "Rightarrow" to "⇒", "Leftarrow" to "⇐", "Leftrightarrow" to "⇔", "iff" to "⟺",
        "implies" to "⟹", "mapsto" to "↦", "forall" to "∀", "exists" to "∃", "nexists" to "∄",
        "in" to "∈", "notin" to "∉", "ni" to "∋", "subset" to "⊂", "subseteq" to "⊆",
        "supset" to "⊃", "supseteq" to "⊇", "cup" to "∪", "cap" to "∩", "emptyset" to "∅",
        "varnothing" to "∅", "land" to "∧", "lor" to "∨", "neg" to "¬", "lnot" to "¬",
        "therefore" to "∴", "because" to "∵", "dots" to "…", "ldots" to "…", "cdots" to "⋯",
        "vdots" to "⋮", "ddots" to "⋱", "angle" to "∠", "perp" to "⊥", "parallel" to "∥",
        "degree" to "°", "prime" to "′", "ell" to "ℓ", "hbar" to "ℏ", "Re" to "ℜ", "Im" to "ℑ",
        "aleph" to "ℵ", "quad" to "  ", "qquad" to "    ", "," to " ", ";" to " ", ":" to " ", "!" to "",
        "%" to "%", "{" to "{", "}" to "}", "&" to "&", "#" to "#", "_" to "_", "\$" to "\$",
    )

    private val bigOps: Map<String, String> = mapOf(
        "sum" to "∑", "prod" to "∏", "coprod" to "∐",
        "int" to "∫", "iint" to "∬", "iiint" to "∭", "oint" to "∮",
        "bigcup" to "⋃", "bigcap" to "⋂", "bigoplus" to "⨁", "bigotimes" to "⨂",
    )

    private val functions: Set<String> = setOf(
        "sin", "cos", "tan", "cot", "sec", "csc", "arcsin", "arccos", "arctan",
        "sinh", "cosh", "tanh", "log", "ln", "lg", "exp", "lim", "limsup", "liminf",
        "max", "min", "sup", "inf", "det", "dim", "gcd", "arg", "mod", "bmod", "pmod",
        "ker", "deg", "hom", "Pr",
    )

    private val bigOpSymbols: Set<String> = bigOps.values.toSet()

    fun parse(source: String): MathNode = Scanner(source).parseSequence(null)

    private class Scanner(source: String) {
        private val chars: CharArray = source.trim { it.isWhitespace() }.toCharArray()
        private var index: Int = 0

        private val isAtEnd: Boolean get() = index >= chars.size
        private val current: Char? get() = if (isAtEnd) null else chars[index]

        private fun skipSpaces() {
            while (!isAtEnd && chars[index].isWhitespace()) index += 1
        }

        private fun startsWith(s: String): Boolean {
            if (index + s.length > chars.size) return false
            for (k in s.indices) {
                if (chars[index + k] != s[k]) return false
            }
            return true
        }

        fun parseSequence(stopAt: String?): MathNode {
            val nodes = mutableListOf<MathNode>()
            while (!isAtEnd) {
                if (stopAt != null && startsWith(stopAt)) break
                if (stopAt == "}" && current == '}') break
                if (stopAt == "]" && current == ']') break
                if (current == '{') {
                    nodes.add(parseBracedGroup())
                    continue
                }
                if (current == '}') {
                    index += 1
                    continue
                }
                nodes.add(parseScriptable())
            }
            return if (nodes.size == 1) nodes[0] else MathNode.Row(nodes)
        }

        private fun parseBracedGroup(): MathNode {
            skipSpaces()
            if (current != '{') return parseAtom()
            index += 1
            val inner = parseSequence("}")
            if (current == '}') index += 1
            return inner
        }

        private fun parseBracketArg(): MathNode? {
            skipSpaces()
            if (current != '[') return null
            index += 1
            val inner = parseSequence("]")
            if (current == ']') index += 1
            return inner
        }

        private fun parseScriptable(): MathNode {
            var base = parseAtom()
            var sup: MathNode? = null
            var sub: MathNode? = null
            while (true) {
                skipSpaces()
                if (current == '^' && sup == null) {
                    index += 1
                    sup = parseBracedGroup()
                } else if (current == '_' && sub == null) {
                    index += 1
                    sub = parseBracedGroup()
                } else {
                    break
                }
            }
            if (sup != null || sub != null) {
                if (base is MathNode.Op && bigOpSymbols.contains(base.symbol)) {
                    return MathNode.BigOp(symbol = base.symbol, lower = sub, upper = sup)
                }
                if (base is MathNode.Text && !base.italic && base.text == "lim") {
                    return MathNode.BigOp(symbol = "lim", lower = sub, upper = sup)
                }
                base = MathNode.Script(base = base, sup = sup, sub = sub)
            }
            return base
        }

        private fun parseAtom(): MathNode {
            skipSpaces()
            val ch = current ?: return MathNode.Text("", false)
            if (ch == '{') return parseBracedGroup()
            if (ch == '\\') return parseCommand()
            if (ch.isDigit()) {
                val sb = StringBuilder()
                while (true) {
                    val c = current ?: break
                    if (!c.isDigit() && c != '.') break
                    sb.append(c)
                    index += 1
                }
                return MathNode.Number(sb.toString())
            }
            if (ch.isLetter()) {
                index += 1
                return MathNode.Text(ch.toString(), true)
            }
            index += 1
            if ("+-=<>*/|!,:;()[]".indexOf(ch) >= 0) return MathNode.Op(ch.toString())
            return MathNode.Text(ch.toString(), false)
        }

        private fun parseRawBracedText(): String {
            skipSpaces()
            if (current != '{') return ""
            index += 1
            val out = StringBuilder()
            var depth = 1
            while (current != null) {
                val c = chars[index]
                index += 1
                if (c == '{') depth += 1
                else if (c == '}') {
                    depth -= 1
                    if (depth == 0) break
                }
                out.append(c)
            }
            return out.toString()
        }

        private fun parseCommand(): MathNode {
            index += 1 // skip '\'
            val first = current ?: return MathNode.Text("\\", false)
            if (!first.isLetter()) {
                index += 1
                if (first == '\\') return MathNode.Text("\n", false)
                if (first == '(' || first == '[') return MathNode.Op(first.toString())
                if (first == ')' || first == ']') return MathNode.Op(first.toString())
                return MathNode.Op(symbols[first.toString()] ?: first.toString())
            }
            val cmd = StringBuilder()
            while (true) {
                val c = current ?: break
                if (!c.isLetter()) break
                cmd.append(c)
                index += 1
            }
            val name = cmd.toString()
            return when (name) {
                "frac", "dfrac", "tfrac" -> {
                    val num = parseBracedGroup()
                    val den = parseBracedGroup()
                    MathNode.Fraction(num, den)
                }
                "sqrt" -> {
                    val idx = parseBracketArg()
                    val body = parseBracedGroup()
                    MathNode.Sqrt(index = idx, body = body)
                }
                "left" -> {
                    skipSpaces()
                    val leftDelim = readDelimiter()
                    val body = parseSequence("\\right")
                    var rightDelim = ""
                    if (startsWith("\\right")) {
                        index += 6
                        skipSpaces()
                        rightDelim = readDelimiter()
                    }
                    MathNode.Delimited(left = leftDelim, right = rightDelim, body = body)
                }
                "begin" -> {
                    val env = parseRawBracedText()
                    parseEnvironment(env)
                }
                "vec", "hat", "bar", "tilde", "overline", "underline" ->
                    MathNode.Accent(kind = name, body = parseBracedGroup())
                "text", "textrm" -> MathNode.Text(parseRawBracedText(), false)
                "mathrm", "mathbf", "boldsymbol", "mathbb", "mathcal", "mathsf", "mathtt" ->
                    MathNode.Styled(style = name, body = parseBracedGroup())
                else -> {
                    val big = bigOps[name]
                    when {
                        big != null -> MathNode.Op(big)
                        functions.contains(name) -> MathNode.Text(name, false)
                        symbols.containsKey(name) -> MathNode.Op(symbols[name]!!)
                        else -> MathNode.Text(name, false)
                    }
                }
            }
        }

        private fun readDelimiter(): String {
            val c = current ?: return ""
            if (c == '.') {
                index += 1
                return ""
            }
            if (c == '\\') {
                index += 1
                val next = current ?: return ""
                index += 1
                if (next == '{') return "{"
                if (next == '}') return "}"
                return next.toString()
            }
            index += 1
            return c.toString()
        }

        private fun parseEnvironment(env: String): MathNode {
            val endTag = "\\end{$env}"
            val raw = StringBuilder()
            while (!isAtEnd && !startsWith(endTag)) {
                raw.append(chars[index])
                index += 1
            }
            if (startsWith(endTag)) index += endTag.length
            val rowStrings = raw.toString().split("\\\\")
            val rows = mutableListOf<List<MathNode>>()
            for (rowStr in rowStrings) {
                val trimmed = rowStr.trim()
                if (trimmed.isEmpty()) continue
                rows.add(trimmed.split("&").map { MathParser.parse(it) })
            }
            return MathNode.Matrix(rows = rows, style = env)
        }
    }
}
