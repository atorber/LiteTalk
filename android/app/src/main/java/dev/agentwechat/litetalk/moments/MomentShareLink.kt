package dev.agentwechat.litetalk.moments

import java.net.URLDecoder
import java.util.Locale
import dev.agentwechat.litetalk.i18n.tr

/**
 * 朋友圈分享卡片的地址与文案规则，移植自 iOS `MomentsModel.MomentShare` 与 `LinkCard.webAddress`。
 *
 * 公众号文章地址（`public_url`）只接受 mp.weixin.qq.com 的 `/s` 路径与白名单 query；其余分享退回
 * 通用 http(s) 校验（`web_url`）。两者都缺失或不合格时卡片不可点按。
 */
internal object MomentShareLink {
    const val MAX_URL_BYTES = 8192

    private val allowedQuery = setOf(
        "__biz", "mid", "idx", "sn", "chksm", "scene", "subscene", "srcid", "from",
        "isappinstalled", "clicktime", "enterid", "ascene", "wx_header", "lang",
    )

    /** 严格校验公众号文章地址；合格时返回原串，否则返回 null。 */
    fun destination(publicUrl: String?): String? {
        val value = publicUrl ?: return null
        if (utf8Length(value) !in 1..MAX_URL_BYTES) return null
        if (value.any { it == '\\' || it.isWhitespace() || it.isISOControl() }) return null
        val split = value.indexOf("://")
        if (split <= 0) return null
        if (!value.substring(0, split).equals("https", ignoreCase = true)) return null
        val rest = value.substring(split + 3)
        val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) rest.length else it }
        val authority = rest.substring(0, authorityEnd)
        val tail = rest.substring(authorityEnd)
        if (tail.contains('#')) return null
        val (host, port) = splitAuthority(authority) ?: return null
        if (!host.equals("mp.weixin.qq.com", ignoreCase = true)) return null
        if (authority.contains('@')) return null
        if (port != null && port != 443) return null
        val question = tail.indexOf('?')
        val path = if (question < 0) tail else tail.substring(0, question)
        val query = if (question < 0) null else tail.substring(question + 1)
        if (path != "/s" && !path.startsWith("/s/")) return null
        if (!query.isNullOrEmpty()) {
            for (item in query.split('&')) {
                if (item.isEmpty()) continue
                if (item.substringBefore('=') !in allowedQuery) return null
                if (!cleanQueryValue(item.substringAfter('=', ""))) return null
            }
        }
        return value
    }

    /** 通用 http(s) 地址校验（iOS `LinkCard.webAddress`）：合格时返回规范化后的地址，否则返回 null。 */
    fun webAddress(value: String?): String? {
        val raw = value ?: return null
        if (utf8Length(raw) !in 1..MAX_URL_BYTES) return null
        if (raw.any { it == '\\' || it.isWhitespace() || it.isISOControl() }) return null
        val split = raw.indexOf("://")
        if (split <= 0) return null
        val scheme = raw.substring(0, split).lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") return null
        val rest = raw.substring(split + 3)
        val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) rest.length else it }
        val authority = rest.substring(0, authorityEnd)
        if (authority.isEmpty() || authority.contains('@') || authority.contains('%')) return null
        val (host, port) = splitAuthority(authority) ?: return null
        if (host.isEmpty()) return null
        if (port != null && port !in 1..65535) return null
        var tail = rest.substring(authorityEnd)
        if (tail.isEmpty()) tail = "/"
        tail = escapeTail(tail)
        val defaultPort = if (scheme == "https") 443 else 80
        val normalized = buildString {
            append(scheme).append("://").append(host.lowercase(Locale.ROOT))
            if (port != null && port != defaultPort) append(':').append(port)
            append(tail)
        }
        if (utf8Length(normalized) !in 1..MAX_URL_BYTES) return null
        return normalized
    }

    /** 分享卡片可打开的地址：文章地址优先，否则退回通用 http(s)。 */
    fun openable(publicUrl: String?, webUrl: String?): String? = destination(publicUrl) ?: webAddress(webUrl)

    fun fallbackTitle(kind: String): String = when (kind) {
        "channels" -> tr("视频号内容")
        "channels_mega_video" -> tr("视频号长视频")
        "channels_live" -> tr("视频号直播")
        "finder_card" -> tr("视频号名片")
        "finder_topic" -> tr("视频号话题")
        "finder_shop" -> tr("视频号商品")
        "music" -> tr("音乐分享")
        "ting_listen" -> tr("听一听")
        "ting_category" -> tr("听一听歌单")
        "note" -> tr("微信笔记")
        "chat_history" -> tr("聊天记录")
        "stream_video" -> tr("视频分享")
        "mini_program" -> tr("小程序")
        "lite_app" -> tr("轻应用")
        "sticker_pack" -> tr("表情专辑")
        "coupon" -> tr("卡券")
        "game" -> tr("游戏")
        "article" -> tr("分享文章")
        "app_share" -> tr("应用分享")
        else -> tr("链接分享")
    }

    fun kindLabel(kind: String): String = when (kind) {
        "channels" -> tr("视频号")
        "channels_mega_video" -> tr("视频号长视频")
        "channels_live" -> tr("视频号直播")
        "finder_card" -> tr("视频号名片")
        "finder_topic" -> tr("视频号话题")
        "finder_shop" -> tr("视频号小店")
        "article" -> tr("公众号")
        "music" -> tr("音乐")
        "ting_listen" -> tr("听一听")
        "ting_category" -> tr("听一听歌单")
        "note" -> tr("笔记")
        "chat_history" -> tr("聊天记录")
        "stream_video" -> tr("视频分享")
        "mini_program" -> tr("小程序")
        "lite_app" -> tr("轻应用")
        "sticker_pack" -> tr("表情专辑")
        "coupon" -> tr("卡券")
        "game" -> tr("游戏")
        "app_share" -> tr("应用分享")
        else -> tr("链接分享")
    }

    /** 卡片来源行：只有种类名时只显示种类，否则显示「种类 · 来源」。 */
    fun sourceLabel(kind: String, source: String): String {
        val prefix = kindLabel(kind)
        return if (source.isBlank() || source == prefix) prefix else "$prefix · $source"
    }

    private fun utf8Length(value: String): Int = value.toByteArray(Charsets.UTF_8).size

    /** 拆分 authority 为 host 与 port；格式不对时返回 null。 */
    private fun splitAuthority(authority: String): Pair<String, Int?>? {
        if (authority.startsWith("[")) {
            val close = authority.indexOf(']')
            if (close < 0) return null
            val host = authority.substring(0, close + 1)
            val after = authority.substring(close + 1)
            val port = when {
                after.isEmpty() -> null
                after.startsWith(":") -> after.substring(1).let { if (it.isEmpty()) null else it.toIntOrNull() ?: return null }
                else -> return null
            }
            return host to port
        }
        val colon = authority.lastIndexOf(':')
        if (colon < 0) return authority to null
        val raw = authority.substring(colon + 1)
        val port = if (raw.isEmpty()) null else raw.toIntOrNull() ?: return null
        return authority.substring(0, colon) to port
    }

    /** query 值解码后不得含控制字符；无法解码视为不合格。 */
    private fun cleanQueryValue(raw: String): Boolean {
        val decoded = try {
            URLDecoder.decode(raw, "UTF-8")
        } catch (error: IllegalArgumentException) {
            return false
        }
        return decoded.none { it.isISOControl() }
    }

    /** iOS 在 URLComponents 解析失败时对这几个字符做百分号转义后重试。 */
    private fun escapeTail(tail: String): String = buildString(tail.length + 8) {
        for (c in tail) {
            append(
                when (c) {
                    '|' -> "%7C"
                    '^' -> "%5E"
                    '[' -> "%5B"
                    ']' -> "%5D"
                    '{' -> "%7B"
                    '}' -> "%7D"
                    '`' -> "%60"
                    '"' -> "%22"
                    '<' -> "%3C"
                    '>' -> "%3E"
                    else -> c.toString()
                }
            )
        }
    }
}
