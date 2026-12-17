@testable import ChatCore
#if canImport(WebKit)
import WebKit
#endif
import Foundation
import XCTest

final class WeChatWebViewerTests: XCTestCase {
    func testArticleReaderScopeAndOutputBounds() throws {
        let url = try XCTUnwrap(URL(string: "https://mp.weixin.qq.com/s?__biz=org&mid=1&pass_ticket=x&exportkey=y#auth"))
        XCTAssertTrue(OfficialArticle.accepts(url))
        XCTAssertEqual(OfficialArticle.publicLink(url)?.absoluteString, "https://mp.weixin.qq.com/s?__biz=org&mid=1")
        for other in ["https://mp.weixin.qq.com.test/s", "https://a@mp.weixin.qq.com/s", "https://mp.weixin.qq.com:123/s", "http://mp.weixin.qq.com/s"] {
            XCTAssertFalse(OfficialArticle.accepts(try XCTUnwrap(URL(string: other))))
        }
        XCTAssertNil(OfficialArticle.decode(#"{"title":"","author":"","account":"","published":"","blocks":[]}"#))
        XCTAssertNil(OfficialArticle.decode(String(repeating: "a", count: 2_097_153)))
    }

    #if canImport(WebKit)
    @MainActor
    func testArticleVisitorDropsHiddenMarkupAndCredentials() async throws {
        let config = WKWebViewConfiguration()
        config.websiteDataStore = .nonPersistent()
        let page = WKWebView(frame: .zero, configuration: config)
        let html = """
        <h1 id="activity-name">标题</h1><div id="js_content">
        <h2>正文</h2><script>secret()</script><p hidden>hidden</p>
        <p><strong>项目</strong> <a href="https://example.org/path?pass_ticket=private">链接</a></p>
        <blockquote>引用</blockquote><ol><li>第一条</li></ol>
        <p><img data-src="https://mmbiz.qpic.cn/images/x?pass_ticket=private" alt="图片"/>
        <img data-src="https://untrusted.invalid/pixel" /></p></div>
        """
        let command = """
        const location = new URL("https://mp.weixin.qq.com/s/fixture");
        const document = new DOMParser().parseFromString(html, "text/html");
        return \(OfficialArticle.visitor);
        """
        let result: String = try await withCheckedThrowingContinuation { continuation in
            page.callAsyncJavaScript(command, arguments: ["html": html], in: nil, in: .defaultClient) { response in
                do { continuation.resume(returning: try XCTUnwrap(try response.get() as? String)) }
                catch { continuation.resume(throwing: error) }
            }
        }
        let article = try XCTUnwrap(OfficialArticle.decode(result))
        XCTAssertEqual(article.title, "标题")
        XCTAssertTrue(article.markdown.contains("## 正文"))
        XCTAssertTrue(article.markdown.contains("**项目**"))
        XCTAssertTrue(article.markdown.contains("1. 第一条"))
        XCTAssertTrue(article.markdown.contains("[链接](https://example.org/path)"))
        XCTAssertEqual(article.blocks.flatMap { $0.images ?? [] }.map(\.absoluteString), ["https://mmbiz.qpic.cn/images/x"])
        XCTAssertEqual(article.blocks.flatMap { $0.links ?? [] }.map(\.absoluteString), ["https://example.org/path"])
        XCTAssertFalse(article.markdown.contains("untrusted"))
        XCTAssertFalse(article.markdown.contains("secret"))
        XCTAssertFalse(article.markdown.contains("private"))
        XCTAssertFalse(article.markdown.contains("hidden"))
    }
    #endif

    func testA8KeyUpgradeOnlyForWeChatPagesWithoutTicket() {
        XCTAssertTrue(WeChatWebPolicy.needsA8KeyUpgrade(url: URL(string: "https://mp.weixin.qq.com/s/abc")!))
        XCTAssertTrue(WeChatWebPolicy.needsA8KeyUpgrade(url: URL(string: "https://news.qq.com/a")!))
        XCTAssertFalse(WeChatWebPolicy.needsA8KeyUpgrade(
            url: URL(string: "https://mp.weixin.qq.com/s/abc?pass_ticket=x")!))
        XCTAssertFalse(WeChatWebPolicy.needsA8KeyUpgrade(
            url: URL(string: "https://mp.weixin.qq.com/s?exportkey=y")!))
        XCTAssertFalse(WeChatWebPolicy.needsA8KeyUpgrade(url: URL(string: "https://example.com/")!))
        XCTAssertFalse(WeChatWebPolicy.needsA8KeyUpgrade(url: URL(string: "weixin://dl/scan")!))
    }

    func testNavigationSchemes() {
        for scheme in ["http", "https", "about", "blob", "data"] {
            XCTAssertTrue(WeChatWebPolicy.isAllowedNavigationScheme(scheme), scheme)
        }
        for scheme in ["weixin", "javascript", "file", "tel", "mailto", nil] {
            XCTAssertFalse(WeChatWebPolicy.isAllowedNavigationScheme(scheme), scheme ?? "nil")
        }
    }

    func testDataStoreIdentityIsPerAccount() {
        let a = WeChatWebPolicy.accountDataStoreUUID(for: "wxid_a")
        XCTAssertEqual(a, WeChatWebPolicy.accountDataStoreUUID(for: "wxid_a"))
        XCTAssertNotEqual(a, WeChatWebPolicy.accountDataStoreUUID(for: "wxid_b"))
    }

    func testBridgeScriptProvidesTheExpectedSurface() {
        let script = WeChatWebPolicy.bridgeUserScriptSource(accountUsername: "wxid_a", accountDisplayName: "小明\"x")
        for needle in ["WeixinJSBridge", "WeixinJSBridgeReady", "getNetworkType", "imagePreview", "wxid_a", "fail_nosupport", "小明\\\"x"] {
            XCTAssertTrue(script.contains(needle), needle)
        }
    }

    func testDefaultUserAgentIdentifiesTheWeChatClient() {
        let agent = WeChatWebPolicy.defaultUserAgent()
        XCTAssertTrue(agent.contains("MacWechat") && agent.contains("UnifiedPCMac"))
    }

    func testResolutionDecodesBridgeReply() throws {
        let json = #"""
        {"resolvedURL":"https://mp.weixin.qq.com/s/a?pass_ticket=1","actionCode":7,
         "httpHeaders":[{"name":"x-wechat-uin","value":"1"}],"userAgent":"UA","cgiName":"mp-geta8key",
         "authenticated":true}
        """#
        let value = try JSONDecoder().decode(WeChatWebResolution.self, from: Data(json.utf8))
        XCTAssertEqual(value.url?.host(), "mp.weixin.qq.com")
        XCTAssertEqual(value.httpHeaders.first?.name, "x-wechat-uin")
        XCTAssertTrue(value.authenticated)
    }

    func testExtendedBridgeScriptFontPreferenceAndSingleShotDialog() {
        let script = WeChatWebPolicy.bridgeUserScriptSource(accountUsername: "wxid_a", accountDisplayName: "Alice", fontSizeLevel: 4, networkType: "wwan")
        for needle in [
            "__wxjs_is_wkwebview",
            "weixinPostMessageHandlers",
            "__xiaomeiDispatchBridgeEvent",
            "wx-open-launch-weapp",
            "launchMiniProgram",
            "supportedApis.has(apiName)",
            "scanQRCode"
        ] {
            XCTAssertTrue(script.contains(needle), needle)
        }
        XCTAssertEqual(WeChatWebFontPreference.clamp(0), 1)
        XCTAssertEqual(WeChatWebFontPreference.clamp(9), 5)
        XCTAssertEqual(WeChatWebFontPreference.scalePercent(for: 2), 100)
        XCTAssertEqual(WeChatWebFontPreference.scalePercent(for: 5), 140)
    }

    @MainActor
    func testJSDialogCompletesIdempotently() {
        var alertCalls = 0
        let alertDialog = WeChatWebJSDialog(alert: "hello") { alertCalls += 1 }
        alertDialog.completeAlert()
        alertDialog.cancel()
        XCTAssertEqual(alertCalls, 1)

        var confirmResult: Bool?
        var confirmCalls = 0
        let confirmDialog = WeChatWebJSDialog(confirm: "ok?") {
            confirmCalls += 1
            confirmResult = $0
        }
        confirmDialog.cancel()
        confirmDialog.completeConfirm(true)
        XCTAssertEqual(confirmCalls, 1)
        XCTAssertEqual(confirmResult, false)
    }
}
