package dev.agentwechat.litetalk.scanner

import dev.agentwechat.litetalk.i18n.tr
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** QrScanResult.classify 的 9 类分类与边界（对齐 iOS QRKind.classify）。 */
class QrScanResultTest {
    @Test
    fun paymentPrefixesAreRecognised() {
        assertTrue(QrScanResult.classify("wxp://f2f0abc") is QrScanResult.Payment)
        assertTrue(QrScanResult.classify("weixin://wxpay/bizpayurl?pr=abc") is QrScanResult.Payment)
        assertTrue(QrScanResult.classify("https://payapp.weixin.qq.com/qr/abc") is QrScanResult.Payment)
        assertTrue(QrScanResult.classify("https://wx.tenpay.com/f2f?abc") is QrScanResult.Payment)
    }

    @Test
    fun paymentPrefixIsCaseInsensitiveAndRawIsTrimmed() {
        val result = QrScanResult.classify("  WXP://f2f0abc \n")
        assertTrue(result is QrScanResult.Payment)
        assertEquals("WXP://f2f0abc", result.raw)
    }

    @Test
    fun migrationPrefixesAreRecognised() {
        val weixin = QrScanResult.classify("weixin://dl/chatmigrate?session=1")
        val wxc = QrScanResult.classify("wxchatmigrate://abc")
        assertTrue(weixin is QrScanResult.Migration)
        assertTrue(wxc is QrScanResult.Migration)
        assertTrue(QrScanResult.classify("WEIXIN://DL/CHATMIGRATE") is QrScanResult.Migration)
        assertEquals("wxchatmigrate://abc", wxc.raw)
    }

    @Test
    fun miniProgramPrefixIsCaseSensitiveAndTrimmed() {
        val result = QrScanResult.classify("  #小程序://abc/def  ")
        assertTrue(result is QrScanResult.MiniProgram)
        assertEquals("#小程序://abc/def", result.raw)
        assertTrue(QrScanResult.classify("＃小程序://abc") is QrScanResult.PlainText)
    }

    @Test
    fun desktopLoginRequiresLoginHostAndPathPrefix() {
        assertTrue(QrScanResult.classify("https://login.weixin.qq.com/l/abc") is QrScanResult.DesktopLogin)
        assertTrue(QrScanResult.classify("https://login.wechat.com/l/xyz") is QrScanResult.DesktopLogin)
        assertTrue(QrScanResult.classify("https://LOGIN.WEIXIN.QQ.COM/L/abc") is QrScanResult.DesktopLogin)
        assertTrue(QrScanResult.classify("https://login.weixin.qq.com/home") is QrScanResult.WeChatLink)
        assertTrue(QrScanResult.classify("https://login.weixin.qq.com/lx/abc") is QrScanResult.WeChatLink)
    }

    @Test
    fun personalContactHostAndSubdomains() {
        assertTrue(QrScanResult.classify("https://u.wechat.com/abc") is QrScanResult.PersonalContact)
        assertTrue(QrScanResult.classify("https://abc.u.wechat.com/home") is QrScanResult.PersonalContact)
        assertTrue(QrScanResult.classify("https://U.WECHAT.COM/abc") is QrScanResult.PersonalContact)
        assertTrue(QrScanResult.classify("https://xu.wechat.com/abc") is QrScanResult.WeChatLink)
    }

    @Test
    fun groupOrBizRequiresWeixinHostAndPathPrefix() {
        val group = QrScanResult.classify("https://weixin.qq.com/g/abc")
        val biz = QrScanResult.classify("https://weixin.qq.com/r/abc")
        assertTrue(group is QrScanResult.GroupOrBiz)
        assertTrue(biz is QrScanResult.GroupOrBiz)
        assertTrue(QrScanResult.classify("https://mp.weixin.qq.com/g/abc") is QrScanResult.GroupOrBiz)
        assertTrue(QrScanResult.classify("https://WEIXIN.QQ.COM/G/ABC") is QrScanResult.GroupOrBiz)
        assertTrue(QrScanResult.classify("https://weixin.qq.com/s/abc") is QrScanResult.WeChatLink)
        assertTrue(QrScanResult.classify("https://weixin.qq.com/gx/abc") is QrScanResult.WeChatLink)
    }

    @Test
    fun groupAndBizLabelsDifferByPath() {
        val group = QrScanResult.classify("https://weixin.qq.com/g/abc")
        val biz = QrScanResult.classify("https://weixin.qq.com/r/abc")
        assertEquals(tr("群聊 / 邀请二维码"), group.label)
        assertEquals(tr("公众号 / 服务号二维码"), biz.label)
        assertNotEquals(group.label, biz.label)
    }

    @Test
    fun wechatLinkCoversOtherWechatHosts() {
        assertTrue(QrScanResult.classify("https://mp.weixin.qq.com/s/abc") is QrScanResult.WeChatLink)
        assertTrue(QrScanResult.classify("https://support.wechat.com/foo") is QrScanResult.WeChatLink)
    }

    @Test
    fun webUrlForOtherHttpLinks() {
        val https = QrScanResult.classify("https://example.com/path?q=1")
        val http = QrScanResult.classify("http://example.com")
        assertTrue(https is QrScanResult.WebUrl)
        assertTrue(http is QrScanResult.WebUrl)
        assertEquals("https://example.com/path?q=1", https.raw)
    }

    @Test
    fun urlRawIsTrimmedButCaseIsPreserved() {
        val result = QrScanResult.classify("  https://EXAMPLE.com/Path  ")
        assertTrue(result is QrScanResult.WebUrl)
        assertEquals("https://EXAMPLE.com/Path", result.raw)
        assertEquals(result.raw, (result as QrScanResult.WebUrl).url)
    }

    @Test
    fun nonHttpSchemesAndGarbageArePlainText() {
        assertTrue(QrScanResult.classify("hello world") is QrScanResult.PlainText)
        assertTrue(QrScanResult.classify("weixin://other/path") is QrScanResult.PlainText)
        assertTrue(QrScanResult.classify("ftp://example.com/file") is QrScanResult.PlainText)
        assertTrue(QrScanResult.classify("mailto:a@example.com") is QrScanResult.PlainText)
        assertTrue(QrScanResult.classify("javascript:alert(1)") is QrScanResult.PlainText)
        assertTrue(QrScanResult.classify("www.example.com") is QrScanResult.PlainText)
        assertTrue(QrScanResult.classify("https://exa mple.com") is QrScanResult.PlainText)
        assertTrue(QrScanResult.classify("") is QrScanResult.PlainText)
        assertTrue(QrScanResult.classify("   \n ") is QrScanResult.PlainText)
        assertEquals("", QrScanResult.classify("   ").raw)
    }

    @Test
    fun urlLengthLimitIs8192() {
        val prefix = "https://example.com/"
        val atLimit = prefix + "a".repeat(QrScanResult.MAX_URL_LENGTH - prefix.length)
        assertEquals(QrScanResult.MAX_URL_LENGTH, atLimit.length)
        assertTrue(QrScanResult.classify(atLimit) is QrScanResult.WebUrl)
        val overLimit = atLimit + "a"
        assertEquals(QrScanResult.MAX_URL_LENGTH + 1, overLimit.length)
        assertTrue(QrScanResult.classify(overLimit) is QrScanResult.PlainText)
    }

    @Test
    fun everyKindHasNonEmptyLabel() {
        val samples = listOf(
            "wxp://a",
            "https://login.weixin.qq.com/l/a",
            "#小程序://a",
            "https://u.wechat.com/a",
            "https://weixin.qq.com/g/a",
            "https://mp.weixin.qq.com/s/a",
            "https://example.com/a",
            "weixin://dl/chatmigrate",
            "plain text",
        )
        val kinds = samples.map { QrScanResult.classify(it) }
        assertEquals(9, kinds.map { it::class }.toSet().size)
        kinds.forEach { assertTrue(it.label.isNotBlank()) }
        assertEquals(tr("微信支付 / 收款码"), kinds[0].label)
        assertEquals(tr("确认电脑/网页登录"), kinds[1].label)
        assertEquals(tr("微信小程序短链"), kinds[2].label)
        assertEquals(tr("个人微信名片二维码"), kinds[3].label)
        assertEquals(tr("识别到的网页/微信链接"), kinds[5].label)
        assertEquals(tr("识别到的网页/微信链接"), kinds[6].label)
        assertEquals(tr("聊天记录迁移二维码"), kinds[7].label)
        assertEquals(tr("二维码文本内容"), kinds[8].label)
    }
}
