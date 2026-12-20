package dev.agentwechat.litetalk.web

import java.util.Locale
import dev.agentwechat.litetalk.i18n.tr

/** Where a web page was opened from; the wire numbers are the scenes the WeChat client sends. */
internal enum class WebScene(val wire: Int) {
    Unknown(0),
    DirectChat(1),
    GroupChat(2),
    Moments(3),
    QrCode(4),
    Channels(7),
    Favorites(14),
;

    companion object {
        fun of(wire: Int): WebScene = entries.firstOrNull { it.wire == wire } ?: Unknown
    }
}

/**
 * Port of the iOS `WeChatWebPolicy` (CoreModules/Sources/ChatCore/WeChatWebViewerCore.swift): which hosts need a
 * WeChat identity upgrade, which schemes may navigate, and the browser strings shown to the network.
 */
internal object WebPolicy {
    const val MAX_URL_LENGTH = 8192
    private val exactHosts = setOf("mp.weixin.qq.com", "open.weixin.qq.com", "mp.weixinbridge.com")
    private val suffixes = listOf(".weixin.qq.com", ".qq.com", ".wechat.com")
    private val schemes = setOf("http", "https", "about", "blob", "data")

    fun schemeOf(url: String): String? {
        val index = url.indexOf(':')
        if (index <= 0) return null
        val scheme = url.substring(0, index)
        val ok = scheme.all { it.isLetterOrDigit() || it == '+' || it == '-' || it == '.' }
        return if (ok) scheme.lowercase(Locale.ROOT) else null
    }

    fun hostOf(url: String): String? {
        val scheme = schemeOf(url) ?: return null
        if (scheme != "http" && scheme != "https") return null
        val authority = url.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
        val hostPort = authority.substringAfterLast('@')
        if (hostPort.startsWith("[")) {
            val host = hostPort.substringAfter("[").substringBefore("]").lowercase(Locale.ROOT)
            return host.takeIf { it.isNotEmpty() }
        }
        val host = hostPort.substringBefore(':')
        if (host.isEmpty() || host.any { it.isWhitespace() }) return null
        return host.lowercase(Locale.ROOT)
    }

    fun isHttpUrl(url: String): Boolean {
        if (url.isEmpty() || url.length > MAX_URL_LENGTH || url.any { it.isWhitespace() }) return false
        return hostOf(url) != null
    }

    /** Owned WeChat host without a pass_ticket/exportkey query: the page must be loaded through A8Key. */
    fun needsA8KeyUpgrade(url: String): Boolean {
        val host = hostOf(url) ?: return false
        val owned = host in exactHosts || suffixes.any { host.endsWith(it) }
        if (!owned) return false
        val query = if (url.contains('?')) url.substringAfter('?').substringBefore('#') else ""
        return !(query.contains("pass_ticket=") || query.contains("exportkey="))
    }

    fun isAllowedNavigationScheme(scheme: String?): Boolean = scheme?.lowercase(Locale.ROOT) in schemes

    fun isWeixin110Page(url: String): Boolean {
        val host = hostOf(url) ?: return false
        return host == "weixin110.qq.com" || host.endsWith(".weixin110.qq.com") || host == "weixin110.wechat.com"
    }

    /** The default WebView identity plus the WeChat client suffix, unless the base already carries one. */
    fun defaultUserAgent(base: String, language: String = "zh_CN"): String {
        val trimmed = base.trim()
        if (trimmed.contains("MicroMessenger/")) return trimmed
        return "$trimmed MicroMessenger/8.0.81(0x18005123) NetType/WIFI Language/$language"
    }

    fun displayHost(url: String): String = hostOf(url) ?: tr("网页")
}
