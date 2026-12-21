package dev.agentwechat.litetalk.web

import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

internal data class WebHeader(val name: String, val value: String)

/** One A8Key resolution: where to load, with which browser identity, and what the client recommends. */
internal data class WebResolution(
    val resolvedURL: String,
    val shareURL: String?,
    val title: String?,
    val username: String?,
    val actionCode: Int,
    val httpHeaders: List<WebHeader>,
    val cookieBase64: String?,
    val userAgent: String,
    val cgiName: String,
    val authenticated: Boolean,
) {
    val target: String get() = resolvedURL
    val recommendsExternalBrowser: Boolean get() = actionCode == 4
    val officialAccount: String? get() = username?.takeIf { actionCode == 3 && it.isNotEmpty() }
    val headerMap: Map<String, String> get() = httpHeaders.associate { it.name to it.value }
    val authorizedHosts: Set<String> get() = setOfNotNull(WebPolicy.hostOf(resolvedURL))
    val authStatusText: String get() = if (authenticated) tr("已使用当前微信身份") else tr("未获得微信身份{0}", if (cgiName.isEmpty()) "" else "（$cgiName）")
}

/**
 * `web_a8key` request and reply shapes (Rust crates/wechat-ext-compat/src/webview_a8key.rs; session_ffi.rs adds the
 * generation and account around it). Mirrors iOS resolveWeChatWebPage (App/WorkspaceDirectory.swift).
 */
internal object WebA8Key {
    const val ACTION = "web_a8key"
    const val MAX_COOKIE_BASE64 = 16 * 1024
    const val MAX_HEADERS = 32
    private val headerName = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")

    fun request(
        url: String,
        scene: WebScene,
        reason: Int = 0,
        peerID: String? = null,
        referer: String? = null,
        cookieBase64: String? = null,
    ): JSONObject {
        require(WebPolicy.isHttpUrl(url)) { "web_a8key needs an http(s) url" }
        return JSONObject()
            .put("action", ACTION)
            .put("url", url)
            .put("scene", scene.wire)
            .put("reason", reason)
            .put("platform", "android")
            .put("language", "zh_CN")
            .also { body ->
                peerID?.takeIf { it.isNotBlank() }?.let { body.put("friend_username", it) }
                referer?.takeIf { it.isNotBlank() }?.let { body.put("referer", it) }
                cookieBase64?.takeIf { it.isNotBlank() }?.let { body.put("cookie_base64", it) }
            }
    }

    /** Null unless the reply is a well-formed A8Key resolution with a loadable http(s) target. */
    fun resolve(reply: JSONObject): WebResolution? {
        if (reply.text("kind") != "web_a8key") return null
        val body = reply.optJSONObject("webA8Key") ?: return null
        val resolved = body.text("resolvedURL") ?: return null
        if (!WebPolicy.isHttpUrl(resolved)) return null
        val userAgent = body.text("userAgent") ?: return null
        if (userAgent.isBlank() || userAgent.length > WebPolicy.MAX_URL_LENGTH) return null
        val headers = body.optJSONArray("httpHeaders")?.let { array ->
            (0 until array.length()).mapNotNull { array.optJSONObject(it) }.mapNotNull { header ->
                val name = header.text("name") ?: return@mapNotNull null
                val value = header.text("value") ?: return@mapNotNull null
                WebHeader(name, value)
            }
        } ?: emptyList()
        if (headers.size > MAX_HEADERS) return null
        if (headers.any { !headerName.matches(it.name) || it.value.length > WebPolicy.MAX_URL_LENGTH }) return null
        val cookie = body.text("cookieBase64")?.takeIf { it.length <= MAX_COOKIE_BASE64 }
        return WebResolution(
            resolvedURL = resolved,
            shareURL = body.text("shareURL")?.takeIf { WebPolicy.isHttpUrl(it) },
            title = body.text("title")?.takeIf { it.isNotBlank() }?.take(512),
            username = body.text("username")?.take(128),
            actionCode = body.flexInt("actionCode"),
            httpHeaders = headers,
            cookieBase64 = cookie,
            userAgent = userAgent,
            cgiName = body.text("cgiName") ?: "",
            authenticated = body.optBoolean("authenticated"),
        )
    }
}

private fun JSONObject.text(key: String): String? = optString(key)?.takeIf { it != "null" }

private fun JSONObject.flexInt(key: String): Int {
    val raw = opt(key) ?: return 0
    return when (raw) {
        is Number -> raw.toInt()
        is String -> raw.toIntOrNull() ?: 0
        else -> 0
    }
}
