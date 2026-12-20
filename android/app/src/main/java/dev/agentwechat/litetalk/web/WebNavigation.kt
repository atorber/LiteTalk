package dev.agentwechat.litetalk.web

import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

/** What the host does with a navigation the WebView is about to perform. */
internal sealed interface WebDecision {
    data object Allow : WebDecision
    data object BlockScheme : WebDecision
    data class Resolve(val url: String) : WebDecision
    data class ReloadWithHeaders(val url: String) : WebDecision
}

/** Mutable navigation memory; one instance per open page. */
internal class WebNavigationState {
    var lastA8KeyAttemptedURL: String? = null
    var activeAuthHosts: Set<String> = emptySet()
    var activeAuthHeaders: List<WebHeader> = emptyList()
    var lastHeaderInjectedURL: String? = null
    var hasResolver: Boolean = true
}

/**
 * Port of the iOS `decidePolicyFor` navigation action (WeChatWebViewerCore.swift): owned hosts get an A8Key
 * upgrade once, a main-frame request that lost its identity headers gets them back, other schemes stop here.
 */
internal object WebNavigation {
    fun decide(url: String, isMainFrame: Boolean, requestHeaderNames: Set<String>, state: WebNavigationState): WebDecision {
        if (!WebPolicy.isAllowedNavigationScheme(WebPolicy.schemeOf(url))) return WebDecision.BlockScheme
        if (isMainFrame && state.hasResolver && WebPolicy.needsA8KeyUpgrade(url) && state.lastA8KeyAttemptedURL != url) {
            return WebDecision.Resolve(url)
        }
        val host = WebPolicy.hostOf(url) ?: return WebDecision.Allow
        val first = state.activeAuthHeaders.firstOrNull() ?: return WebDecision.Allow
        if (isMainFrame && host in state.activeAuthHosts && first.name !in requestHeaderNames && state.lastHeaderInjectedURL != url) {
            return WebDecision.ReloadWithHeaders(url)
        }
        return WebDecision.Allow
    }
}

/** A non-web scheme the page tried to open. */
internal sealed interface WebCustomScheme {
    data class AskExternal(val url: String) : WebCustomScheme
    data class Notice(val text: String) : WebCustomScheme
}

internal fun classifyCustomScheme(url: String): WebCustomScheme? {
    val scheme = WebPolicy.schemeOf(url) ?: return null
    return when (scheme) {
        "tel", "mailto", "sms" -> WebCustomScheme.AskExternal(url)
        "weixin" -> when {
            url.startsWith("weixin://profile/") -> WebCustomScheme.Notice(tr("公众号主页入口尚待接入（{0}）", url.removePrefix("weixin://profile/").take(64)))
            else -> WebCustomScheme.Notice(tr("小程序/微信跳转尚待接入"))
        }
        else -> null
    }
}

/** A web link carried by a message row: link card, or the URL of a forwarded rich page. */
internal data class WebLink(val url: String, val title: String?)

internal object WebLinks {
    fun of(payload: String): WebLink? {
        val trimmed = payload.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("{")) return null
        val row = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
        if (row.optBoolean("recalled")) return null
        row.optJSONObject("attachedLink")?.let { link ->
            link.text("url")?.takeIf { WebPolicy.isHttpUrl(it) }?.let { return WebLink(it, link.text("title")) }
        }
        row.optJSONObject("forwardRich")?.optJSONObject("fields")?.let { fields ->
            fields.text("url")?.takeIf { WebPolicy.isHttpUrl(it) }?.let { return WebLink(it, fields.text("title")) }
        }
        return null
    }
}

private fun JSONObject.text(key: String): String? = optString(key)?.takeIf { it != "null" }
