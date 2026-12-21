package dev.agentwechat.litetalk.official

import java.util.Locale

/** 文章链接的打开策略。 */
object OfficialLinks {
    /**
     * 只接受 http / https 且带主机名的链接，返回去掉首尾空白的地址；其余一律返回 null。
     *
     * 对齐 iOS：先构造 URL，再要求 scheme 为 http 或 https，其余链接不交给网页查看器。
     */
    fun openableUrl(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it.isWhitespace() || it.isISOControl() }) return null
        val separator = trimmed.indexOf(':')
        if (separator <= 0) return null
        val scheme = trimmed.substring(0, separator).lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") return null
        val rest = trimmed.substring(separator + 1)
        if (!rest.startsWith("//")) return null
        val authority = rest.removePrefix("//").substringBefore('/').substringBefore('?').substringBefore('#')
        val host = authority.substringAfterLast('@').substringBefore(':')
        return if (host.isNotBlank()) trimmed else null
    }
}
