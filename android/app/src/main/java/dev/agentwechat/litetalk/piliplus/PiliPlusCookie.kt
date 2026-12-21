package dev.agentwechat.litetalk.piliplus

/**
 * Cookie 解析与请求头拼装，对应 iOS `PiliPlusAPI` 中的 `importCookieString` 与 `cookieHeader`。
 * 纯逻辑层，可用单测覆盖。
 */

internal object PiliCookie {

    /** 导入 Cookie 时识别的键。 */
    private val knownKeys = setOf("SESSDATA", "bili_jct", "DedeUserID", "buvid3", "buvid4")

    /**
     * 解析用户粘贴的 Cookie 字符串：按 `;` 拆分、两端去空白、按首个 `=` 分割键值，
     * 未知键忽略、空值忽略，其余覆盖现有字段。返回合并后的新凭据。
     */
    fun parseCookieString(raw: String, current: PiliCredentials): PiliCredentials {
        var next = current
        for (part in raw.split(';')) {
            val trimmed = part.trim()
            if (trimmed.isEmpty()) continue
            val eq = trimmed.indexOf('=')
            if (eq <= 0) continue
            val name = trimmed.substring(0, eq).trim()
            val value = trimmed.substring(eq + 1).trim()
            if (name !in knownKeys || value.isEmpty()) continue
            next = next.withCookie(name, value)
        }
        return next
    }

    /**
     * 请求 Cookie 头：`buvid3 / buvid4` 始终携带（存在时），登录态下再追加
     * `SESSDATA / bili_jct / DedeUserID`，顺序与 iOS 一致。
     */
    fun cookieHeader(credentials: PiliCredentials, includeAuth: Boolean): String {
        val parts = mutableListOf<String>()
        if (credentials.buvid3.isNotEmpty()) parts.add("buvid3=" + credentials.buvid3)
        if (credentials.buvid4.isNotEmpty()) parts.add("buvid4=" + credentials.buvid4)
        if (includeAuth && credentials.isLoggedIn) {
            parts.add("SESSDATA=" + credentials.sessdata)
            parts.add("bili_jct=" + credentials.biliJct)
            parts.add("DedeUserID=" + credentials.dedeUserID)
        }
        return parts.joinToString("; ")
    }

    /**
     * 从响应头提取五类 Cookie。逐条读取 `Set-Cookie`（大小写不敏感），
     * 返回键值对列表；同键后写覆盖语义由调用方 `withCookie` 保证。
     */
    fun extractCookies(headerFields: Map<String, List<String>>): List<Pair<String, String>> {
        val found = mutableListOf<Pair<String, String>>()
        for ((key, values) in headerFields) {
            if (!key.equals("Set-Cookie", ignoreCase = true)) continue
            for (value in values) {
                val pair = value.substringBefore(';').trim()
                val eq = pair.indexOf('=')
                if (eq <= 0) continue
                val name = pair.substring(0, eq).trim()
                val cookieValue = pair.substring(eq + 1).trim()
                if (name in knownKeys && cookieValue.isNotEmpty()) {
                    found.add(name to cookieValue)
                }
            }
        }
        return found
    }

    /**
     * 从扫码成功后的回跳 URL 查询串中提取 `SESSDATA / bili_jct / DedeUserID`。
     * 只用于补齐空字段（`fillCookieIfEmpty`），与 iOS 一致。
     */
    fun parseLoginRedirectQuery(url: String): Map<String, String> {
        val query = url.substringAfter('?', "")
        if (query.isEmpty()) return emptyMap()
        val result = linkedMapOf<String, String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val name = if (eq >= 0) pair.substring(0, eq) else pair
            if (name !in knownKeys) continue
            val value = if (eq >= 0) urlDecode(pair.substring(eq + 1)) else ""
            if (value.isNotEmpty()) result[name] = value
        }
        return result
    }

    /** 百分号解码（`+` 不视为空格，B 站回跳参数不会出现该形态）。 */
    private fun urlDecode(raw: String): String {
        if (!raw.contains('%')) return raw
        return runCatching { java.net.URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
    }
}
