package dev.agentwechat.litetalk.scanner

import dev.agentwechat.litetalk.i18n.tr
import java.net.URI
import java.net.URISyntaxException

/** 群聊邀请路径前缀（iOS：path.hasPrefix("/g/")）。 */
private const val GROUP_PATH_PREFIX = "/g/"

/**
 * 解析成 http/https 的 [URI]。
 *
 * 与 iOS `URL(string:)` 一样按严格语法解析：解析失败、scheme 不是 http/https、
 * 或长度超过 [QrScanResult.MAX_URL_LENGTH] 时都返回 null（调用方按纯文本处理）。
 */
private fun parseHttpUri(text: String): URI? {
    if (text.length > QrScanResult.MAX_URL_LENGTH) return null
    val uri = try {
        URI(text)
    } catch (error: URISyntaxException) {
        return null
    }
    val scheme = uri.scheme?.lowercase() ?: return null
    return if (scheme == "http" || scheme == "https") uri else null
}

/** 取 URL 的小写 path（[QrScanResult.GroupOrBiz] 的标题要用它区分群聊与公众号）。 */
private fun loweredPath(url: String): String = parseHttpUri(url)?.path?.lowercase().orEmpty()

/**
 * 扫码结果分类（对齐 iOS `QRScannerAndPersonalQR.swift` 的 `QRKind`，:55-97）。
 *
 * 纯逻辑：不依赖 android.* / androidx.*，宿主单测直接覆盖。
 *
 * 判定顺序与 iOS 完全一致：
 * 1. 去掉首尾空白得到 [raw]；
 * 2. 小写前缀命中支付码 → [Payment]；
 * 3. 小写前缀命中聊天记录迁移 → [Migration]；
 * 4. 原样前缀命中 `#小程序://`（大小写敏感）→ [MiniProgram]；
 * 5. 能解析成 http/https URL → 按 host / path 分成 [DesktopLogin]、[PersonalContact]、
 *    [GroupOrBiz]、[WeChatLink]、[WebUrl]；
 * 6. 其余（解析失败、非 http scheme、超长 URL）→ [PlainText]。
 *
 * URL 类结果保存去掉首尾空白后的原字符串（等价于 iOS 的 `url.absoluteString`）；
 * host / path 只在判定时取小写比较，不改写原字符串。
 */
internal sealed interface QrScanResult {
    /** 去掉首尾空白后的二维码原文；URL 类结果的 [raw] 与 [url] 相同。 */
    val raw: String

    /** 分类标题（tr 文案），供结果面板使用。 */
    val label: String

    /** 微信支付 / 收款码（wxp://、weixin://wxpay/、payapp、tenpay）。 */
    data class Payment(override val raw: String) : QrScanResult {
        override val label: String get() = tr("微信支付 / 收款码")
    }

    /** 电脑 / 网页登录确认二维码（login.weixin.qq.com 或 login.wechat.com 的 /l/ 路径）。 */
    data class DesktopLogin(val url: String) : QrScanResult {
        override val raw: String get() = url
        override val label: String get() = tr("确认电脑/网页登录")
    }

    /** 微信小程序短链（`#小程序://` 开头）。 */
    data class MiniProgram(override val raw: String) : QrScanResult {
        override val label: String get() = tr("微信小程序短链")
    }

    /** 个人微信名片二维码（u.wechat.com 及其子域）。 */
    data class PersonalContact(val url: String) : QrScanResult {
        override val raw: String get() = url
        override val label: String get() = tr("个人微信名片二维码")
    }

    /** 群聊邀请（/g/）或公众号 / 服务号（/r/）二维码（weixin.qq.com 及其子域）。 */
    data class GroupOrBiz(val url: String) : QrScanResult {
        override val raw: String get() = url
        override val label: String
            get() = if (loweredPath(url).startsWith(GROUP_PATH_PREFIX)) tr("群聊 / 邀请二维码") else tr("公众号 / 服务号二维码")
    }

    /** 其它微信域名链接（host 含 wechat.com 或 weixin.qq.com）。 */
    data class WeChatLink(val url: String) : QrScanResult {
        override val raw: String get() = url
        override val label: String get() = tr("识别到的网页/微信链接")
    }

    /** 普通网页链接（其它 http/https）。 */
    data class WebUrl(val url: String) : QrScanResult {
        override val raw: String get() = url
        override val label: String get() = tr("识别到的网页/微信链接")
    }

    /** 聊天记录迁移二维码（weixin://dl/chatmigrate 或 wxchatmigrate://）。 */
    data class Migration(override val raw: String) : QrScanResult {
        override val label: String get() = tr("聊天记录迁移二维码")
    }

    /** 纯文本（不是 http/https 链接，也没有命中任何微信前缀）。 */
    data class PlainText(override val raw: String) : QrScanResult {
        override val label: String get() = tr("二维码文本内容")
    }

    companion object {
        /** URL 长度上限：超过按纯文本处理（与 web/WebPolicy.kt 的上限一致）。 */
        const val MAX_URL_LENGTH = 8192

        private val PAYMENT_PREFIXES = listOf(
            "wxp://",
            "weixin://wxpay/",
            "https://payapp.weixin.qq.com/qr/",
            "https://wx.tenpay.com/f2f",
        )
        private val MIGRATION_PREFIXES = listOf("weixin://dl/chatmigrate", "wxchatmigrate://")
        private const val MINI_PROGRAM_PREFIX = "#小程序://"
        private const val LOGIN_WEIXIN_HOST = "login.weixin.qq.com"
        private const val LOGIN_WECHAT_HOST = "login.wechat.com"
        private const val LOGIN_PATH_PREFIX = "/l/"
        private const val CONTACT_HOST = "u.wechat.com"
        private const val CONTACT_HOST_SUFFIX = ".u.wechat.com"
        private const val BIZ_HOST = "weixin.qq.com"
        private const val BIZ_HOST_SUFFIX = ".weixin.qq.com"
        private const val BIZ_PATH_PREFIX = "/r/"

        /** 按 iOS `QRKind.classify` 的规则给二维码原文分类。 */
        fun classify(text: String): QrScanResult {
            val trimmed = text.trim()
            val lower = trimmed.lowercase()
            if (PAYMENT_PREFIXES.any { lower.startsWith(it) }) return Payment(trimmed)
            if (MIGRATION_PREFIXES.any { lower.startsWith(it) }) return Migration(trimmed)
            if (trimmed.startsWith(MINI_PROGRAM_PREFIX)) return MiniProgram(trimmed)
            val uri = parseHttpUri(trimmed) ?: return PlainText(trimmed)
            val host = uri.host?.lowercase().orEmpty()
            val path = uri.path?.lowercase().orEmpty()
            return when {
                (host == LOGIN_WEIXIN_HOST || host == LOGIN_WECHAT_HOST) && path.startsWith(LOGIN_PATH_PREFIX) ->
                    DesktopLogin(trimmed)
                host == CONTACT_HOST || host.endsWith(CONTACT_HOST_SUFFIX) -> PersonalContact(trimmed)
                (host == BIZ_HOST || host.endsWith(BIZ_HOST_SUFFIX)) &&
                    (path.startsWith(GROUP_PATH_PREFIX) || path.startsWith(BIZ_PATH_PREFIX)) -> GroupOrBiz(trimmed)
                host.contains("wechat.com") || host.contains("weixin.qq.com") -> WeChatLink(trimmed)
                else -> WebUrl(trimmed)
            }
        }
    }
}
