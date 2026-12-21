import CryptoKit
import Foundation
#if canImport(SwiftUI) && canImport(WebKit)
import Observation
import SwiftUI
import WebKit
#endif
#if os(iOS)
import Photos
import UIKit
import Vision
#endif

/// Where a page was opened from. The values are the scene numbers the WeChat client sends.
public enum WeChatWebScene: UInt32, Sendable, Equatable {
    case unknown = 0
    case directChat = 1
    case groupChat = 2
    case moments = 3
    case qrCode = 4
    case channels = 7
    case favorites = 14
}

public struct WeChatWebHeader: Codable, Equatable, Hashable, Sendable {
    public let name: String
    public let value: String

    public init(name: String, value: String) {
        self.name = name
        self.value = value
    }
}

/// WeChat's answer for one web address. It carries credential material: keep it in memory only.
public struct WeChatWebResolution: Codable, Equatable, Sendable {
    public let resolvedURL: String
    public let shareURL: String?
    public let title: String?
    public let content: String?
    public let username: String?
    public let a8key: String?
    public let actionCode: UInt32
    public let antispamTicket: String?
    public let httpHeaders: [WeChatWebHeader]
    public let cookieBase64: String?
    public let userAgent: String
    public let cgiName: String
    public let accountUsername: String?
    public let clientVersionHex: String?
    public let authenticated: Bool

    public var url: URL? { URL(string: resolvedURL) }

    public init(resolvedURL: String, shareURL: String? = nil, title: String? = nil, content: String? = nil,
                username: String? = nil, a8key: String? = nil, actionCode: UInt32 = 0,
                antispamTicket: String? = nil, httpHeaders: [WeChatWebHeader] = [], cookieBase64: String? = nil,
                userAgent: String, cgiName: String, accountUsername: String? = nil,
                clientVersionHex: String? = nil, authenticated: Bool) {
        self.resolvedURL = resolvedURL
        self.shareURL = shareURL
        self.title = title
        self.content = content
        self.username = username
        self.a8key = a8key
        self.actionCode = actionCode
        self.antispamTicket = antispamTicket
        self.httpHeaders = httpHeaders
        self.cookieBase64 = cookieBase64
        self.userAgent = userAgent
        self.cgiName = cgiName
        self.accountUsername = accountUsername
        self.clientVersionHex = clientVersionHex
        self.authenticated = authenticated
    }
}

public enum WeChatWebPolicy {
    private static let exactHosts: Set<String> = ["mp.weixin.qq.com", "open.weixin.qq.com", "mp.weixinbridge.com"]
    private static let suffixes = [".weixin.qq.com", ".qq.com", ".wechat.com"]

    /// WeChat-owned pages that do not yet carry an authorization ticket.
    public static func needsA8KeyUpgrade(url: URL) -> Bool {
        guard let scheme = url.scheme?.lowercased(), scheme == "http" || scheme == "https",
              let host = url.host?.lowercased(), !host.isEmpty else { return false }
        let owned = exactHosts.contains(host) || suffixes.contains { host.hasSuffix($0) }
        guard owned else { return false }
        let query = url.query ?? ""
        return !(query.contains("pass_ticket=") || query.contains("exportkey="))
    }

    /// Other schemes would launch another app without the person asking for it.
    public static func isAllowedNavigationScheme(_ scheme: String?) -> Bool {
        guard let scheme = scheme?.lowercased() else { return false }
        return ["http", "https", "about", "blob", "data"].contains(scheme)
    }

    /// One stable storage identity per WeChat account, so pages never share cookies across accounts.
    public static func accountDataStoreUUID(for account: String) -> UUID {
        let digest = SHA256.hash(data: Data(("xiaomei.webview.account:" + account).utf8))
        var bytes = Array(digest.prefix(16))
        bytes[6] = (bytes[6] & 0x0F) | 0x50
        bytes[8] = (bytes[8] & 0x3F) | 0x80
        return UUID(uuid: (bytes[0], bytes[1], bytes[2], bytes[3], bytes[4], bytes[5], bytes[6], bytes[7],
                           bytes[8], bytes[9], bytes[10], bytes[11], bytes[12], bytes[13], bytes[14], bytes[15]))
    }

    #if canImport(WebKit)
    @MainActor
    public static func clearAccountWebsiteData(for account: String) async {
        let types = WKWebsiteDataStore.allWebsiteDataTypes()
        if #available(iOS 17.0, macOS 14.0, *) {
            let uuid = accountDataStoreUUID(for: account)
            let store = WKWebsiteDataStore(forIdentifier: uuid)
            await store.removeData(ofTypes: types, modifiedSince: .distantPast)
            try? await WKWebsiteDataStore.remove(forIdentifier: uuid)
        }
        await WKWebsiteDataStore.default().removeData(
            ofTypes: [
                WKWebsiteDataTypeDiskCache,
                WKWebsiteDataTypeMemoryCache,
                WKWebsiteDataTypeOfflineWebApplicationCache,
            ],
            modifiedSince: .distantPast
        )
    }
    #endif

    public static func defaultUserAgent(language: String = "zh_CN") -> String {
        let net = WeChatWebNetworkMonitor.shared.uaNetType
        #if os(iOS)
        let v = ProcessInfo.processInfo.operatingSystemVersion
        let osVersion = v.patchVersion > 0
            ? "\(v.majorVersion)_\(v.minorVersion)_\(v.patchVersion)"
            : "\(v.majorVersion)_\(v.minorVersion)"
        return "Mozilla/5.0 (iPhone; CPU iPhone OS \(osVersion) like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Mobile/15E148 MicroMessenger/8.0.81(0x18005123) NetType/\(net) Language/\(language)"
        #else
        return "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) MicroMessenger/7.0.20.1781(0x6700143B) MacWechat/3.8.7(0x13080712) UnifiedPCMac NetType/\(net) Language/\(language)"
        #endif
    }

    private static func jsonString(_ value: String?) -> String {
        guard let value, let data = try? JSONSerialization.data(withJSONObject: [value]),
              let text = String(data: data, encoding: .utf8) else { return "null" }
        return String(text.dropFirst().dropLast())
    }

    /// Script that gives WeChat article pages and embedded frames the browser bridge they expect.
    public static func bridgeUserScriptSource(
        accountUsername: String?,
        accountDisplayName: String?,
        fontSizeLevel: Int = 2,
        networkType: String = "wifi"
    ) -> String {
        let clampedFont = WeChatWebFontPreference.clamp(fontSizeLevel)
        let scalePct = WeChatWebFontPreference.scalePercent(for: clampedFont)
        return """
        (function () {
          if (window.WeixinJSBridge) { return; }
          window.__wxjs_is_wkwebview = true;
          window.__wxjs_environment = "browser";
          window.weixinPostMessageHandlers = (window.webkit && window.webkit.messageHandlers) || {};
          window.__xiaomei_account = { username: \(jsonString(accountUsername)), name: \(jsonString(accountDisplayName)) };
          window.__xiaomei_font_level = \(clampedFont);
          window.__xiaomei_network_type = \(jsonString(networkType));
          var isMain = false;
          try { isMain = (window === window.top); } catch (e) {}
          var supportedApis = new Set([
            "checkJsApi", "getNetworkType", "getFontSizeCallback", "menu:setfont",
            "imagePreview", "previewImage", "closeWindow", "preVerifyJSAPI", "reportAction",
            "kvReport", "getInstallState", "openUrlWithExtraWebview", "openWebViewUseFastLoad",
            "openUrl", "openUrlByExtBrowser", "launchMiniProgram", "openEmbeddedWeApp",
            "profile", "openBizProfile", "setNavigationBarColor", "setPageTitle",
            "showToast", "copyText", "setClipboardData", "disableBounceScroll",
            "hideOptionMenu", "showOptionMenu", "hideAllNonBaseMenuItem",
            "updateAppMessageShareData", "updateTimelineShareData", "sendAppMessage",
            "scanQRCode"
          ]);
          var post = function (message) {
            try { window.webkit.messageHandlers.wxBridge.postMessage(message); } catch (e) {}
          };
          var respond = function (cb, data) {
            if (typeof cb === "function") { try { cb(data); } catch (e) {} }
          };
          var listeners = {};
          var callbacks = {};
          var nextCbId = 1;
          var dispatchEvent = function (name, data) {
            var arr = listeners[name] || [];
            for (var i = 0; i < arr.length; i++) {
              try { arr[i](data); } catch (e) {}
            }
          };
          window.__xiaomeiDispatchBridgeEvent = dispatchEvent;
          window.__xiaomeiResolveBridgeCallback = function (cbId, result) {
            var cb = callbacks[cbId];
            if (!cb) { return; }
            delete callbacks[cbId];
            respond(cb, result || {});
          };
          var handle = function (name, params, cb) {
            params = params || {};
            switch (name) {
              case "getNetworkType": {
                var nt = window.__xiaomei_network_type || "wifi";
                var msg = nt === "none" ? "network_type:fail" : "network_type:" + nt;
                respond(cb, { err_msg: msg, networkType: nt });
                break;
              }
              case "getFontSizeCallback":
              case "menu:setfont":
                respond(cb, { fontSize: window.__xiaomei_font_level || 2, fontScale: "\(scalePct)%", err_msg: name + ":ok" });
                break;
              case "imagePreview":
              case "previewImage":
                post({ action: "imagePreview", current: params.current || "", urls: params.urls || [] });
                respond(cb, { err_msg: name + ":ok" });
                break;
              case "closeWindow":
                post({ action: "closeWindow" });
                respond(cb, { err_msg: "closeWindow:ok" });
                break;
              case "checkJsApi": {
                var rawList = params.jsApiList || [];
                if (typeof rawList === "string") {
                  try { rawList = JSON.parse(rawList); } catch (e) { rawList = []; }
                }
                var map = {};
                if (Array.isArray(rawList)) {
                  for (var i = 0; i < rawList.length; i++) {
                    var apiName = String(rawList[i] || "");
                    if (apiName) { map[apiName] = supportedApis.has(apiName); }
                  }
                }
                respond(cb, { checkResult: JSON.stringify(map), err_msg: "checkJsApi:ok" });
                break;
              }
              case "openUrlWithExtraWebview":
              case "openWebViewUseFastLoad":
              case "openUrl": {
                var u = params.url || params.webUrl || "";
                if (u) {
                  post({ action: "openInAppUrl", url: String(u) });
                  respond(cb, { err_msg: name + ":ok" });
                } else {
                  respond(cb, { err_msg: name + ":fail invalid url" });
                }
                break;
              }
              case "openUrlByExtBrowser": {
                var eu = params.url || "";
                if (eu) {
                  post({ action: "openExternalBrowser", url: String(eu) });
                  respond(cb, { err_msg: "openUrlByExtBrowser:ok" });
                } else {
                  respond(cb, { err_msg: "openUrlByExtBrowser:fail invalid url" });
                }
                break;
              }
              case "launchMiniProgram":
              case "openEmbeddedWeApp":
                post({
                  action: "launchMiniProgram",
                  appId: params.appId || params.appid || "",
                  username: params.username || params.userName || "",
                  path: params.path || ""
                });
                respond(cb, { err_msg: name + ":ok" });
                break;
              case "profile":
              case "openBizProfile":
                post({ action: "openBizProfile", username: params.username || params.userName || "" });
                respond(cb, { err_msg: name + ":ok" });
                break;
              case "setNavigationBarColor":
                post({ action: "setNavColor", color: params.color || "", backgroundColor: params.backgroundColor || "" });
                respond(cb, { err_msg: "setNavigationBarColor:ok" });
                break;
              case "setPageTitle":
                if (params.title) {
                  document.title = String(params.title);
                  post({ action: "setTitle", title: String(params.title) });
                }
                respond(cb, { err_msg: "setPageTitle:ok" });
                break;
              case "showToast":
                post({ action: "showToast", title: String(params.title || params.wording || "") });
                respond(cb, { err_msg: "showToast:ok" });
                break;
              case "copyText":
              case "setClipboardData":
                post({ action: "copyText", text: String(params.text || params.data || "") });
                respond(cb, { err_msg: name + ":ok" });
                break;
              case "disableBounceScroll":
                post({ action: "disableBounce", disable: !!params.disable });
                respond(cb, { err_msg: "disableBounceScroll:ok" });
                break;
              case "hideOptionMenu":
              case "hideAllNonBaseMenuItem":
                post({ action: "optionMenu", hidden: true });
                respond(cb, { err_msg: name + ":ok" });
                break;
              case "showOptionMenu":
                post({ action: "optionMenu", hidden: false });
                respond(cb, { err_msg: "showOptionMenu:ok" });
                break;
              case "updateAppMessageShareData":
              case "updateTimelineShareData":
              case "sendAppMessage":
                post({
                  action: "shareMeta",
                  title: String(params.title || ""),
                  desc: String(params.desc || ""),
                  link: String(params.link || ""),
                  imgUrl: String(params.imgUrl || params.img_url || "")
                });
                respond(cb, { err_msg: name + ":ok" });
                break;
              case "scanQRCode": {
                var id = nextCbId++;
                callbacks[id] = cb;
                post({ action: "scanQRCode", cbId: id, needResult: Number(params.needResult || 0) });
                break;
              }
              case "preVerifyJSAPI":
              case "reportAction":
              case "kvReport":
              case "getInstallState":
                respond(cb, { err_msg: name + ":ok" });
                break;
              default:
                // Unsupported native-only features return fail_nosupport so pages fall back cleanly.
                respond(cb, { err_msg: name + ":fail_nosupport" });
            }
          };
          window.WeixinJSBridge = {
            invoke: function (name, params, cb) { handle(name, params, cb); },
            call: function (name, params, cb) { handle(name, params, cb); },
            on: function (name, cb) {
              if (typeof cb === "function") { (listeners[name] = listeners[name] || []).push(cb); }
            },
            log: function () {},
            _handleMessageFromWeixin: function (msg) {
              try {
                if (msg && msg.__event_id) { dispatchEvent(msg.__event_id, msg.__params || {}); }
                else if (msg && msg.func) { dispatchEvent(msg.func, msg.params || {}); }
              } catch (e) {}
            }
          };
          var wireOpenTags = function () {
            if (!isMain) { return; }
            var tags = document.querySelectorAll("wx-open-launch-weapp");
            for (var i = 0; i < tags.length; i++) {
              var tag = tags[i];
              if (tag.getAttribute("data-xm-bound") === "1") { continue; }
              tag.setAttribute("data-xm-bound", "1");
              try {
                var tpl = tag.querySelector("script[type='text/wxtag-template'], template");
                if (tpl) {
                  var html = tpl.tagName === "TEMPLATE" ? tpl.innerHTML : (tpl.textContent || "");
                  if (html) {
                    var box = document.createElement("div");
                    box.style.cursor = "pointer";
                    box.innerHTML = html;
                    tag.appendChild(box);
                  }
                }
                tag.addEventListener("click", function () {
                  post({
                    action: "launchMiniProgram",
                    appId: this.getAttribute("appid") || "",
                    username: this.getAttribute("username") || "",
                    path: this.getAttribute("path") || ""
                  });
                });
              } catch (e) {}
            }
          };
          var wireLongPressImage = function () {
            if (!isMain || window.__xmImgLongPressBound) { return; }
            window.__xmImgLongPressBound = true;
            try {
              if (!document.getElementById("xm-img-callout-style")) {
                var st = document.createElement("style");
                st.id = "xm-img-callout-style";
                st.textContent = "img{-webkit-touch-callout:none;}";
                (document.head || document.documentElement).appendChild(st);
              }
            } catch (e) {}
            var timer = null;
            var startX = 0;
            var startY = 0;
            var suppressClickUntil = 0;
            var clear = function () {
              if (timer) { clearTimeout(timer); timer = null; }
            };
            var resolveImgSrc = function (img) {
              if (!img) { return ""; }
              var raw = img.currentSrc || img.src || img.getAttribute("data-src") || img.getAttribute("data-original") || "";
              if (!raw) { return ""; }
              try { return new URL(raw, location.href).href; } catch (e) { return raw; }
            };
            document.addEventListener("touchstart", function (ev) {
              clear();
              if (!ev.touches || ev.touches.length !== 1) { return; }
              var target = ev.target;
              var img = target && target.closest ? target.closest("img") : null;
              if (!img) { return; }
              var src = resolveImgSrc(img);
              var ls = src.toLowerCase();
              if (ls.indexOf("http://") !== 0 && ls.indexOf("https://") !== 0) { return; }
              startX = ev.touches[0].clientX;
              startY = ev.touches[0].clientY;
              timer = setTimeout(function () {
                timer = null;
                suppressClickUntil = Date.now() + 800;
                var imgs = document.querySelectorAll("img");
                var urls = [];
                var seen = new Set();
                for (var i = 0; i < imgs.length && urls.length < 50; i++) {
                  var u = resolveImgSrc(imgs[i]);
                  if ((u.toLowerCase().indexOf("http://") === 0 || u.toLowerCase().indexOf("https://") === 0) && !seen.has(u)) {
                    seen.add(u);
                    urls.push(u);
                  }
                }
                if (!seen.has(src)) { urls.unshift(src); }
                post({ action: "longPressImage", url: src, urls: urls });
              }, 500);
            }, { passive: true, capture: true });
            document.addEventListener("touchmove", function (ev) {
              if (!timer || !ev.touches || ev.touches.length !== 1) { clear(); return; }
              var dx = Math.abs(ev.touches[0].clientX - startX);
              var dy = Math.abs(ev.touches[0].clientY - startY);
              if (dx > 12 || dy > 12) { clear(); }
            }, { passive: true, capture: true });
            document.addEventListener("touchend", clear, { passive: true, capture: true });
            document.addEventListener("touchcancel", clear, { passive: true, capture: true });
            document.addEventListener("scroll", clear, { passive: true, capture: true });
            document.addEventListener("click", function (ev) {
              if (Date.now() < suppressClickUntil) {
                ev.preventDefault();
                ev.stopPropagation();
              }
            }, true);
          };
          var ready = function () {
            try { document.dispatchEvent(new Event("WeixinJSBridgeReady")); } catch (e) {}
            wireOpenTags();
            wireLongPressImage();
            if (isMain && typeof MutationObserver !== "undefined" && document.body) {
              try {
                var obs = new MutationObserver(wireOpenTags);
                obs.observe(document.body, { childList: true, subtree: true });
              } catch (e) {}
            }
          };
          if (document.readyState === "loading") {
            document.addEventListener("DOMContentLoaded", ready);
          } else {
            ready();
          }
        })();
        """
    }
}

#if canImport(SwiftUI) && canImport(WebKit)

public typealias WeChatWebResolver = @MainActor (
    _ url: URL, _ reason: UInt32, _ referer: URL?, _ cookieBase64: String?
) async -> WeChatWebResolution?

@Observable
@MainActor
public final class WeChatWebController {
    public var currentURL: URL
    public var pageTitle = ""
    public var estimatedProgress = 0.0
    public var isLoading = false
    public var canGoBack = false
    public var canGoForward = false
    public var isAuthenticated = false
    public var authStatusText = ""
    public var authAccountLabel: String?
    public var lastCookieBase64: String?
    public var lastCgiName: String?
    public var errorMessage: String?
    public var previewImageURLs: [URL] = []
    public var previewInitialURL: URL?
    public var recommendedExternalURL: URL?
    public var resolvedShareURL: URL?
    public var resolvedTitle: String?
    public var resolvedUsername: String?
    public var lastActionCode: UInt32 = 0
    public var scrapedShareTitle: String?
    public var scrapedShareDesc: String?
    public var scrapedShareLink: URL?
    public var scrapedShareImageURL: String?
    public var pendingDialog: WeChatWebJSDialog?
    public var pendingExternalSchemeURL: URL?
    public var downloadedFileURL: URL?
    public var toastMessage: String?
    public var optionMenuHidden = false
    public var isTranslated = false
    public var translationMode: WeChatWebTranslationMode = .original
    public var cachedTranslations: [String] = []
    public var isTranslating = false
    public var longPressedImageURL: URL?
    public var longPressedImageGallery: [URL] = []
    public var detectedImageQRCode: String?
    public var fontSizeLevel: Int = WeChatWebFontPreference.load()
    public var shouldDismiss = false

    @ObservationIgnored public var reauthenticateAction: (() -> Void)?
    @ObservationIgnored public weak var webView: WKWebView?

    public init(url: URL) { currentURL = url }

    public func showToast(_ text: String) {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        toastMessage = trimmed
        Task { @MainActor [weak self] in
            try? await Task.sleep(for: .seconds(2))
            if self?.toastMessage == trimmed {
                self?.toastMessage = nil
            }
        }
    }

    public func goBack() { webView?.goBack() }
    public func goForward() { webView?.goForward() }
    public func reload() {
        errorMessage = nil
        isTranslated = false
        translationMode = .original
        cachedTranslations = []
        if webView?.url == nil { reauthenticateAction?() } else { webView?.reload() }
    }
    public func stopLoading() { webView?.stopLoading() }
    public func reauthenticate() { reauthenticateAction?() }
}

private final class WeakScriptHandler: NSObject, WKScriptMessageHandler {
    weak var target: WKScriptMessageHandler?
    init(_ target: WKScriptMessageHandler) { self.target = target }

    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        target?.userContentController(userContentController, didReceive: message)
    }
}

/// Owns one account-scoped web view and loads pages through WeChat's address authorization.
@MainActor
public final class WeChatWebHost: NSObject, WKNavigationDelegate, WKUIDelegate, WKScriptMessageHandler, WKDownloadDelegate {
    public let webView: WKWebView
    private let controller: WeChatWebController
    private let resolver: WeChatWebResolver?
    private let bridgeActions: WeChatWebBridgeActions
    private let accountDisplayName: String?
    private var observations: [NSKeyValueObservation] = []
    private var loadTask: Task<Void, Never>?
    private var started = false
    private let initialURL: URL
    private var activeAuthHosts: Set<String> = []
    private var activeAuthHeaders: [WeChatWebHeader] = []
    private var lastHeaderInjectedURL: String?
    private var lastA8KeyAttemptedURL: String?
    private var activeDownloadDestinations: [ObjectIdentifier: URL] = [:]
    private var isTornDown = false

    public init(controller: WeChatWebController, initialURL: URL, accountID: String?,
                accountDisplayName: String?, resolver: WeChatWebResolver?,
                bridgeActions: WeChatWebBridgeActions = .init()) {
        self.controller = controller
        self.resolver = resolver
        self.bridgeActions = bridgeActions
        self.initialURL = initialURL
        self.accountDisplayName = accountDisplayName
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = accountID.map {
            WKWebsiteDataStore(forIdentifier: WeChatWebPolicy.accountDataStoreUUID(for: $0))
        } ?? .nonPersistent()
        configuration.defaultWebpagePreferences.allowsContentJavaScript = true
        #if os(iOS)
        configuration.allowsInlineMediaPlayback = true
        configuration.mediaTypesRequiringUserActionForPlayback = []
        #endif
        let script = WKUserScript(
            source: WeChatWebPolicy.bridgeUserScriptSource(
                accountUsername: accountID,
                accountDisplayName: accountDisplayName,
                fontSizeLevel: controller.fontSizeLevel,
                networkType: WeChatWebNetworkMonitor.shared.jsNetworkType
            ),
            injectionTime: .atDocumentStart,
            forMainFrameOnly: false
        )
        configuration.userContentController.addUserScript(script)
        webView = WKWebView(frame: .zero, configuration: configuration)
        super.init()
        configuration.userContentController.add(WeakScriptHandler(self), name: "wxBridge")
        webView.navigationDelegate = self
        webView.uiDelegate = self
        webView.allowsBackForwardNavigationGestures = true
        webView.customUserAgent = WeChatWebPolicy.defaultUserAgent()
        controller.webView = webView
        controller.authAccountLabel = accountDisplayName
        controller.reauthenticateAction = { [weak self] in self?.reauthenticate() }
        observe()
    }

    private func observe() {
        let c = controller
        observations = [
            webView.observe(\.title, options: [.new]) { view, _ in
                let title = view.title ?? ""
                Task { @MainActor in if !title.isEmpty { c.pageTitle = title } }
            },
            webView.observe(\.url, options: [.new]) { view, _ in
                let url = view.url
                Task { @MainActor in if let url { c.currentURL = url } }
            },
            webView.observe(\.estimatedProgress, options: [.new]) { view, _ in
                let value = view.estimatedProgress
                Task { @MainActor in c.estimatedProgress = value }
            },
            webView.observe(\.isLoading, options: [.new]) { view, _ in
                let value = view.isLoading
                Task { @MainActor in c.isLoading = value }
            },
            webView.observe(\.canGoBack, options: [.new]) { view, _ in
                let value = view.canGoBack
                Task { @MainActor in c.canGoBack = value }
            },
            webView.observe(\.canGoForward, options: [.new]) { view, _ in
                let value = view.canGoForward
                Task { @MainActor in c.canGoForward = value }
            },
        ]
    }

    /// Load the first page once.
    public func startIfNeeded() {
        guard !started else { return }
        started = true
        navigate(initialURL, reason: 0, referer: nil, force: false)
    }

    public func reauthenticate() {
        lastA8KeyAttemptedURL = nil
        navigate(controller.currentURL, reason: 1, referer: nil, force: true)
    }

    private nonisolated static var downloadsDirectoryURL: URL {
        FileManager.default.temporaryDirectory.appendingPathComponent("WeChatWebDownloads", isDirectory: true)
    }

    public nonisolated static func cleanupDownloadedTempFile(_ url: URL?) {
        guard let url, url.isFileURL else { return }
        let fm = FileManager.default
        let rootPath = downloadsDirectoryURL.standardizedFileURL.resolvingSymlinksInPath().path
        let filePath = url.standardizedFileURL.resolvingSymlinksInPath().path
        let prefix = rootPath.hasSuffix("/") ? rootPath : (rootPath + "/")
        guard filePath.hasPrefix(prefix) else { return }
        try? fm.removeItem(atPath: filePath)
    }

    public nonisolated static func pruneStaleDownloads(maxAge: TimeInterval = 24 * 60 * 60) {
        let fm = FileManager.default
        let dir = downloadsDirectoryURL
        guard let items = try? fm.contentsOfDirectory(
            at: dir,
            includingPropertiesForKeys: [.contentModificationDateKey, .creationDateKey],
            options: [.skipsHiddenFiles]
        ) else { return }
        let cutoff = Date().addingTimeInterval(-maxAge)
        for item in items {
            let values = try? item.resourceValues(forKeys: [.contentModificationDateKey, .creationDateKey])
            let timestamp = values?.contentModificationDate ?? values?.creationDate ?? .distantPast
            if timestamp < cutoff {
                cleanupDownloadedTempFile(item)
            }
        }
    }

    public func pauseMediaPlayback() {
        guard !isTornDown else { return }
        webView.pauseAllMediaPlayback()
    }

    public func teardown() {
        guard !isTornDown else { return }
        isTornDown = true
        loadTask?.cancel()
        loadTask = nil
        observations.removeAll()
        controller.pendingDialog?.cancel()
        controller.pendingDialog = nil
        for url in activeDownloadDestinations.values {
            Self.cleanupDownloadedTempFile(url)
        }
        activeDownloadDestinations.removeAll()
        if let downloaded = controller.downloadedFileURL {
            controller.downloadedFileURL = nil
            Self.cleanupDownloadedTempFile(downloaded)
        }
        controller.reauthenticateAction = nil
        controller.webView = nil
        webView.stopLoading()
        webView.pauseAllMediaPlayback()
        webView.closeAllMediaPresentations { }
        webView.configuration.userContentController.removeScriptMessageHandler(forName: "wxBridge")
        webView.configuration.userContentController.removeAllUserScripts()
        webView.navigationDelegate = nil
        webView.uiDelegate = nil
    }

    private func isAuthorizedHost(_ host: String) -> Bool {
        if activeAuthHosts.contains(host) { return true }
        return activeAuthHosts.contains { authHost in
            (host.hasSuffix("." + authHost) || authHost.hasSuffix("." + host))
                && (host.hasSuffix(".weixin.qq.com") || host.hasSuffix(".qq.com") || host.hasSuffix(".wechat.com"))
        }
    }

    private func navigate(_ url: URL, reason: UInt32, referer: URL?, force: Bool) {
        loadTask?.cancel()
        controller.errorMessage = nil
        controller.recommendedExternalURL = nil
        controller.scrapedShareTitle = nil
        controller.scrapedShareDesc = nil
        controller.scrapedShareLink = nil
        controller.scrapedShareImageURL = nil
        controller.isTranslated = false
        controller.translationMode = .original
        controller.cachedTranslations = []
        controller.isLoading = true
        lastA8KeyAttemptedURL = url.absoluteString
        let wantsResolution = force || WeChatWebPolicy.needsA8KeyUpgrade(url: url)
        loadTask = Task { @MainActor [weak self] in
            guard let self else { return }
            var request = URLRequest(url: url)
            if wantsResolution, let resolver,
               let resolution = await resolver(url, reason, referer, controller.lastCookieBase64) {
                guard !Task.isCancelled else { return }
                let target = resolution.url ?? url
                lastA8KeyAttemptedURL = target.absoluteString
                controller.lastActionCode = resolution.actionCode
                controller.resolvedShareURL = resolution.shareURL.flatMap(URL.init(string:))
                controller.resolvedTitle = resolution.title?.trimmingCharacters(in: .whitespacesAndNewlines)
                controller.resolvedUsername = resolution.username?.trimmingCharacters(in: .whitespacesAndNewlines)
                if controller.pageTitle.isEmpty, let resolvedTitle = controller.resolvedTitle, !resolvedTitle.isEmpty {
                    controller.pageTitle = resolvedTitle
                }
                if resolution.actionCode == 4 {
                    controller.recommendedExternalURL = target
                }
                request = URLRequest(url: target)
                for header in resolution.httpHeaders {
                    request.setValue(header.value, forHTTPHeaderField: header.name)
                }
                var hosts = Set<String>()
                if let h = url.host?.lowercased(), !h.isEmpty { hosts.insert(h) }
                if let h = target.host?.lowercased(), !h.isEmpty { hosts.insert(h) }
                activeAuthHosts = hosts
                activeAuthHeaders = resolution.httpHeaders
                lastHeaderInjectedURL = nil
                webView.customUserAgent = resolution.userAgent
                controller.lastCookieBase64 = resolution.cookieBase64 ?? controller.lastCookieBase64
                controller.lastCgiName = resolution.cgiName
                controller.isAuthenticated = resolution.authenticated
                controller.authStatusText = resolution.authenticated
                    ? "已使用当前微信身份" : "未获得微信身份（\(resolution.cgiName)）"
            } else {
                guard !Task.isCancelled else { return }
                webView.customUserAgent = WeChatWebPolicy.defaultUserAgent()
                activeAuthHosts = []
                activeAuthHeaders = []
                controller.lastActionCode = 0
                controller.resolvedShareURL = nil
                controller.resolvedTitle = nil
                controller.resolvedUsername = nil
                controller.isAuthenticated = false
                controller.authStatusText = resolver == nil ? "未连接微信" : "未获得微信身份"
            }
            webView.load(request)
        }
    }

    // MARK: WKNavigationDelegate

    public func webView(_ webView: WKWebView, decidePolicyFor navigationAction: WKNavigationAction,
                        decisionHandler: @escaping @MainActor (WKNavigationActionPolicy) -> Void) {
        guard let url = navigationAction.request.url else { decisionHandler(.cancel); return }
        if !WeChatWebPolicy.isAllowedNavigationScheme(url.scheme) {
            handleCustomScheme(url)
            decisionHandler(.cancel)
            return
        }
        let isMainFrame = navigationAction.targetFrame?.isMainFrame == true
        let triggersA8Key = navigationAction.navigationType == .linkActivated
            || navigationAction.navigationType == .formSubmitted
            || navigationAction.navigationType == .other
        if isMainFrame, triggersA8Key, resolver != nil,
           WeChatWebPolicy.needsA8KeyUpgrade(url: url),
           lastA8KeyAttemptedURL != url.absoluteString {
            decisionHandler(.cancel)
            navigate(url, reason: 1, referer: webView.url, force: false)
            return
        }
        // A redirect on the authorized host drops custom headers; load it again with them.
        if isMainFrame,
           navigationAction.navigationType != .backForward,
           let host = url.host?.lowercased(), isAuthorizedHost(host),
           let first = activeAuthHeaders.first,
           navigationAction.request.value(forHTTPHeaderField: first.name) == nil,
           lastHeaderInjectedURL != url.absoluteString {
            lastHeaderInjectedURL = url.absoluteString
            var request = navigationAction.request
            for header in activeAuthHeaders { request.setValue(header.value, forHTTPHeaderField: header.name) }
            decisionHandler(.cancel)
            webView.load(request)
            return
        }
        decisionHandler(.allow)
    }

    public func webView(_ webView: WKWebView, decidePolicyFor navigationResponse: WKNavigationResponse,
                        decisionHandler: @escaping @MainActor (WKNavigationResponsePolicy) -> Void) {
        if navigationResponse.canShowMIMEType {
            decisionHandler(.allow)
        } else {
            decisionHandler(.download)
        }
    }

    public func webView(_ webView: WKWebView, navigationAction: WKNavigationAction, didBecome download: WKDownload) {
        download.delegate = self
    }

    public func webView(_ webView: WKWebView, navigationResponse: WKNavigationResponse, didBecome download: WKDownload) {
        download.delegate = self
    }

    public func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        if controller.fontSizeLevel != 2 {
            let script = WeChatWebFontPreference.applyScript(level: controller.fontSizeLevel)
            webView.evaluateJavaScript(script, in: nil, in: .defaultClient, completionHandler: nil)
        }
        webView.evaluateJavaScript(WeChatWebPageScripts.extractMetadataScript, in: nil, in: .defaultClient) { [weak self] result in
            guard let self,
                  let raw = try? result.get() as? String,
                  let data = raw.data(using: .utf8),
                  let obj = try? JSONSerialization.jsonObject(with: data) as? [String: String] else { return }
            Task { @MainActor [weak self] in
                guard let self else { return }
                let metaTitle = (obj["title"] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                let metaDesc = (obj["desc"] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                let metaImage = (obj["image"] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                let metaURL = (obj["url"] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                if controller.scrapedShareTitle == nil && !metaTitle.isEmpty {
                    controller.scrapedShareTitle = metaTitle
                }
                if controller.scrapedShareDesc == nil && !metaDesc.isEmpty {
                    controller.scrapedShareDesc = metaDesc
                }
                if controller.scrapedShareImageURL == nil && !metaImage.isEmpty {
                    controller.scrapedShareImageURL = metaImage
                }
                if controller.scrapedShareLink == nil,
                   let parsedMetaURL = URL(string: metaURL),
                   ["http", "https"].contains(parsedMetaURL.scheme?.lowercased() ?? "") {
                    controller.scrapedShareLink = parsedMetaURL
                }
            }
        }
    }

    public func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        report(error)
    }

    public func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!,
                        withError error: Error) {
        report(error)
    }

    private func report(_ error: Error) {
        let ns = error as NSError
        if ns.domain == NSURLErrorDomain && ns.code == NSURLErrorCancelled { return }
        // Ignore WebKit 102 ("Frame load interrupted") and 204 ("Plug-in handled load") produced by downloads/policy redirects.
        if ns.domain == "WebKitErrorDomain" && (ns.code == 102 || ns.code == 204) { return }
        controller.errorMessage = ns.localizedDescription
    }

    private func handleCustomScheme(_ url: URL) {
        guard let scheme = url.scheme?.lowercased() else { return }
        if scheme == "tel" || scheme == "mailto" {
            controller.pendingExternalSchemeURL = url
            return
        }
        if scheme == "weixin" {
            let host = (url.host ?? "").lowercased()
            let comps = URLComponents(url: url, resolvingAgainstBaseURL: false)
            let path = url.path.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
            if host == "profile", !path.isEmpty {
                bridgeActions.onOpenOfficialAccount?(path)
                return
            }
            if host == "dl", (path.hasPrefix("business") || path.hasPrefix("weapp")) {
                let items = comps?.queryItems ?? []
                let appId = items.first(where: { $0.name.lowercased() == "appid" })?.value
                let username = items.first(where: { $0.name.lowercased() == "username" })?.value
                let pagePath = items.first(where: { $0.name.lowercased() == "path" })?.value
                if (appId?.isEmpty == false || username?.isEmpty == false), let onLaunch = bridgeActions.onLaunchMiniProgram {
                    onLaunch(appId, username, pagePath)
                    return
                }
            }
        }
    }

    // MARK: WKDownloadDelegate

    public func download(_ download: WKDownload, decideDestinationUsing response: URLResponse,
                         suggestedFilename: String,
                         completionHandler: @escaping @MainActor @Sendable (URL?) -> Void) {
        let dir = Self.downloadsDirectoryURL
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        Self.pruneStaleDownloads()
        let rawName = (suggestedFilename.isEmpty ? (response.suggestedFilename ?? "download.bin") : suggestedFilename)
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "..", with: "_")
        let safeName = rawName.isEmpty ? "download.bin" : rawName
        let dest = dir.appendingPathComponent("\(UUID().uuidString.prefix(8))-\(safeName)")
        try? FileManager.default.removeItem(at: dest)
        activeDownloadDestinations[ObjectIdentifier(download)] = dest
        completionHandler(dest)
    }

    public func downloadDidFinish(_ download: WKDownload) {
        let key = ObjectIdentifier(download)
        if let dest = activeDownloadDestinations.removeValue(forKey: key) {
            if let previous = controller.downloadedFileURL, previous != dest {
                Self.cleanupDownloadedTempFile(previous)
            }
            controller.downloadedFileURL = dest
        }
    }

    public func download(_ download: WKDownload, didFailWithError error: Error, resumeData: Data?) {
        if let failedDest = activeDownloadDestinations.removeValue(forKey: ObjectIdentifier(download)) {
            Self.cleanupDownloadedTempFile(failedDest)
        }
        controller.showToast("文件下载失败：\(error.localizedDescription)")
    }

    // MARK: WKUIDelegate

    public func webView(_ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration,
                        for navigationAction: WKNavigationAction, windowFeatures: WKWindowFeatures) -> WKWebView? {
        if let url = navigationAction.request.url, WeChatWebPolicy.isAllowedNavigationScheme(url.scheme) {
            navigate(url, reason: 1, referer: webView.url, force: false)
        }
        return nil
    }

    public func webView(_ webView: WKWebView, runJavaScriptAlertPanelWithMessage message: String,
                        initiatedByFrame frame: WKFrameInfo, completionHandler: @escaping @MainActor () -> Void) {
        controller.pendingDialog?.cancel()
        controller.pendingDialog = WeChatWebJSDialog(alert: message, handler: completionHandler)
    }

    public func webView(_ webView: WKWebView, runJavaScriptConfirmPanelWithMessage message: String,
                        initiatedByFrame frame: WKFrameInfo, completionHandler: @escaping @MainActor (Bool) -> Void) {
        controller.pendingDialog?.cancel()
        controller.pendingDialog = WeChatWebJSDialog(confirm: message, handler: completionHandler)
    }

    public func webView(_ webView: WKWebView, runJavaScriptTextInputPanelWithPrompt prompt: String,
                        defaultText: String?, initiatedByFrame frame: WKFrameInfo,
                        completionHandler: @escaping @MainActor (String?) -> Void) {
        controller.pendingDialog?.cancel()
        controller.pendingDialog = WeChatWebJSDialog(prompt: prompt, defaultText: defaultText, handler: completionHandler)
    }

    // MARK: WKScriptMessageHandler

    public func userContentController(_ userContentController: WKUserContentController,
                                      didReceive message: WKScriptMessage) {
        guard let body = message.body as? [String: Any], let action = body["action"] as? String else { return }
        let isMainFrame = message.frameInfo.isMainFrame
        switch action {
        case "imagePreview":
            let urls = (body["urls"] as? [String] ?? []).compactMap(URL.init(string:))
                .filter { ["http", "https"].contains($0.scheme?.lowercased() ?? "") }
            guard !urls.isEmpty else { return }
            let current = (body["current"] as? String).flatMap(URL.init(string:))
            controller.previewImageURLs = urls
            controller.previewInitialURL = current.flatMap { urls.contains($0) ? $0 : nil } ?? urls[0]
        case "closeWindow":
            guard isMainFrame else { return }
            controller.shouldDismiss = true
        case "openInAppUrl":
            guard isMainFrame,
                  let raw = body["url"] as? String,
                  let url = URL(string: raw),
                  WeChatWebPolicy.isAllowedNavigationScheme(url.scheme) else { return }
            navigate(url, reason: 1, referer: webView.url, force: false)
        case "openExternalBrowser":
            guard isMainFrame,
                  let raw = body["url"] as? String,
                  let url = URL(string: raw),
                  ["http", "https"].contains(url.scheme?.lowercased() ?? "") else { return }
            controller.recommendedExternalURL = url
        case "launchMiniProgram":
            guard isMainFrame else { return }
            let appId = (body["appId"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
            let username = (body["username"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
            let path = (body["path"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
            guard appId?.isEmpty == false || username?.isEmpty == false else { return }
            bridgeActions.onLaunchMiniProgram?(appId, username, path)
        case "openBizProfile":
            guard isMainFrame,
                  let username = (body["username"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
                  !username.isEmpty else { return }
            bridgeActions.onOpenOfficialAccount?(username)
        case "setTitle":
            guard isMainFrame,
                  let t = (body["title"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
                  !t.isEmpty else { return }
            controller.pageTitle = t
        case "showToast":
            guard isMainFrame, let t = body["title"] as? String else { return }
            controller.showToast(t)
        case "copyText":
            guard isMainFrame, let text = body["text"] as? String, !text.isEmpty else { return }
            #if os(iOS)
            UIPasteboard.general.string = text
            #elseif os(macOS)
            NSPasteboard.general.clearContents()
            NSPasteboard.general.setString(text, forType: .string)
            #endif
            controller.showToast("已复制")
        case "disableBounce":
            guard isMainFrame else { return }
            #if os(iOS)
            let disable = (body["disable"] as? Bool) ?? false
            webView.scrollView.bounces = !disable
            #endif
        case "optionMenu":
            guard isMainFrame else { return }
            controller.optionMenuHidden = (body["hidden"] as? Bool) ?? false
        case "shareMeta":
            guard isMainFrame else { return }
            let t = (body["title"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            let d = (body["desc"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            let l = (body["link"] as? String).flatMap(URL.init(string:))
            let img = (body["imgUrl"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            if !t.isEmpty { controller.scrapedShareTitle = t }
            if !d.isEmpty { controller.scrapedShareDesc = d }
            if let l, ["http", "https"].contains(l.scheme?.lowercased() ?? "") { controller.scrapedShareLink = l }
            if !img.isEmpty { controller.scrapedShareImageURL = img }
        case "longPressImage":
            guard isMainFrame,
                  let raw = body["url"] as? String,
                  let url = URL(string: raw),
                  ["http", "https"].contains(url.scheme?.lowercased() ?? "") else { return }
            let gallery = (body["urls"] as? [String] ?? [])
                .compactMap(URL.init(string:))
                .filter { ["http", "https"].contains($0.scheme?.lowercased() ?? "") }
            controller.longPressedImageGallery = gallery.isEmpty ? [url] : gallery
            controller.longPressedImageURL = url
        case "scanQRCode":
            guard isMainFrame, let cbId = body["cbId"] as? Int else { return }
            let needResult = (body["needResult"] as? Int ?? 0) != 0
            Task { @MainActor [weak self] in
                guard let self else { return }
                let scanned = await bridgeActions.onScanQRCode?()
                let payload: [String: Any]
                if let scanned, !scanned.isEmpty {
                    payload = ["err_msg": "scanQRCode:ok", "resultStr": scanned]
                    if !needResult {
                        bridgeActions.onHandleQRCodeValue?(scanned)
                    }
                } else {
                    payload = ["err_msg": "scanQRCode:fail cancel"]
                }
                if let data = try? JSONSerialization.data(withJSONObject: payload),
                   let json = String(data: data, encoding: .utf8) {
                    webView.evaluateJavaScript(
                        "window.__xiaomeiResolveBridgeCallback && window.__xiaomeiResolveBridgeCallback(\(cbId), \(json));",
                        in: nil, in: .defaultClient, completionHandler: nil
                    )
                }
            }
        default:
            break
        }
    }
}

#if os(iOS)
private struct WeChatPlatformWebView: UIViewRepresentable {
    let host: WeChatWebHost
    func makeUIView(context: Context) -> WKWebView { host.startIfNeeded(); return host.webView }
    func updateUIView(_ uiView: WKWebView, context: Context) {}
    static func dismantleUIView(_ uiView: WKWebView, coordinator: ()) {
        uiView.pauseAllMediaPlayback()
    }
}
#elseif os(macOS)
private struct WeChatPlatformWebView: NSViewRepresentable {
    let host: WeChatWebHost
    func makeNSView(context: Context) -> WKWebView { host.startIfNeeded(); return host.webView }
    func updateNSView(_ nsView: WKWebView, context: Context) {}
    static func dismantleNSView(_ nsView: WKWebView, coordinator: ()) {
        nsView.pauseAllMediaPlayback()
    }
}
#endif

@MainActor
private final class WeChatWebViewerSession: ObservableObject {
    let controller: WeChatWebController
    let host: WeChatWebHost
    #if canImport(AVFoundation)
    let speechReader = WeChatWebSpeechReader()
    #endif

    init(initialURL: URL, accountID: String?, accountDisplayName: String?,
         resolver: WeChatWebResolver?, bridgeActions: WeChatWebBridgeActions) {
        let controller = WeChatWebController(url: initialURL)
        self.controller = controller
        self.host = WeChatWebHost(
            controller: controller,
            initialURL: initialURL,
            accountID: accountID,
            accountDisplayName: accountDisplayName,
            resolver: resolver,
            bridgeActions: bridgeActions
        )
    }

    deinit {
        let host = self.host
        #if canImport(AVFoundation)
        let speechReader = self.speechReader
        #endif
        if Thread.isMainThread {
            MainActor.assumeIsolated {
                #if canImport(AVFoundation)
                speechReader.stop()
                #endif
                host.teardown()
            }
        } else {
            Task { @MainActor in
                #if canImport(AVFoundation)
                speechReader.stop()
                #endif
                host.teardown()
            }
        }
    }
}

/// An in-app browser that opens WeChat pages (official account articles, H5 pages) as the current account.
public struct WeChatWebViewer: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL
    @StateObject private var session: WeChatWebViewerSession
    @State private var article: OfficialArticle?
    @State private var reading = false
    @State private var unavailable = false
    @State private var prefersReader: Bool
    @State private var promptInputText = ""
    @State private var showSearchBar = false
    @State private var searchQuery = ""
    @State private var searchTotal = 0
    @State private var searchIndex = 0
    @State private var showFontSheet = false
    private var controller: WeChatWebController { session.controller }
    private var host: WeChatWebHost { session.host }
    #if canImport(AVFoundation)
    private var speechReader: WeChatWebSpeechReader { session.speechReader }
    #endif
    public static func supportsReader(_ url: URL) -> Bool { OfficialArticle.accepts(url) }
    private let initialURL: URL
    private let initialTitle: String?
    private let bridgeActions: WeChatWebBridgeActions
    private let extraToolbarItems: (() -> AnyView)?

    public init(initialURL: URL, initialTitle: String? = nil, accountID: String? = nil,
                accountDisplayName: String? = nil, prefersReader: Bool = false, resolver: WeChatWebResolver? = nil,
                bridgeActions: WeChatWebBridgeActions = .init(),
                extraToolbarItems: (() -> AnyView)? = nil) {
        _prefersReader = State(initialValue: prefersReader && Self.supportsReader(initialURL))
        _session = StateObject(wrappedValue: WeChatWebViewerSession(
            initialURL: initialURL,
            accountID: accountID,
            accountDisplayName: accountDisplayName,
            resolver: resolver,
            bridgeActions: bridgeActions
        ))
        self.initialURL = initialURL
        self.initialTitle = initialTitle
        self.bridgeActions = bridgeActions
        self.extraToolbarItems = extraToolbarItems
    }

    private var title: String {
        if !controller.pageTitle.isEmpty { return controller.pageTitle }
        if let resolved = controller.resolvedTitle, !resolved.isEmpty { return resolved }
        return initialTitle ?? controller.currentURL.host() ?? "网页"
    }

    private var shareTitle: String {
        controller.scrapedShareTitle ?? title
    }

    private var shareDescription: String {
        controller.scrapedShareDesc ?? ""
    }

    private var shareThumbURL: String? {
        controller.scrapedShareImageURL
    }

    private var translationMenuTitle: String {
        switch controller.translationMode {
        case .original: return "翻译网页（双语对照）"
        case .bilingual: return "仅显示译文"
        case .translatedOnly: return "还原原文"
        }
    }

    public var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                if controller.isLoading {
                    ProgressView(value: max(0.05, controller.estimatedProgress)).progressViewStyle(.linear)
                }
                if showSearchBar {
                    inPageSearchBar
                }
                if controller.lastActionCode == 3,
                   let biz = controller.resolvedUsername, !biz.isEmpty,
                   let onOpenOA = bridgeActions.onOpenOfficialAccount {
                    HStack(spacing: 10) {
                        Image(systemName: "person.crop.square").foregroundStyle(.teal)
                        Text("关联公众号：\(biz)")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                        Spacer()
                        Button("查看主页") { onOpenOA(biz) }
                            .font(.caption.weight(.medium))
                    }
                    .padding(.horizontal, 12)
                    .padding(.vertical, 8)
                    .background(Color.teal.opacity(0.08))
                }
                if isWeixin110Page || controller.recommendedExternalURL != nil {
                    HStack(spacing: 10) {
                        Image(systemName: "exclamationmark.shield").foregroundStyle(.orange)
                        Text(isWeixin110Page ? "微信客户端安全拦截了当前跳转" : "微信建议在外部浏览器打开此页面")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                        Spacer()
                        Button("直接加载") {
                            controller.recommendedExternalURL = nil
                            host.webView.customUserAgent = WeChatWebPolicy.defaultUserAgent()
                            host.webView.load(URLRequest(url: initialURL))
                        }
                        .font(.caption.weight(.medium))
                        Button("Safari 打开") {
                            openURL(controller.recommendedExternalURL ?? shareAddress)
                        }
                        .font(.caption.weight(.medium))
                    }
                    .padding(.horizontal, 12)
                    .padding(.vertical, 8)
                    .background(Color.orange.opacity(0.10))
                }
                ZStack {
                    WeChatPlatformWebView(host: host)
                    if let message = controller.errorMessage {
                        VStack(spacing: 12) {
                            Image(systemName: "exclamationmark.triangle").font(.largeTitle)
                            Text(message).font(.footnote).multilineTextAlignment(.center)
                            Button("重试") { controller.reauthenticate() }.buttonStyle(.borderedProminent)
                        }
                        .padding(24)
                        .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 14))
                        .padding()
                    }
                    if let toast = controller.toastMessage {
                        VStack {
                            Spacer()
                            Text(toast)
                                .font(.caption.weight(.medium))
                                .foregroundStyle(.white)
                                .padding(.horizontal, 14)
                                .padding(.vertical, 8)
                                .background(.black.opacity(0.78), in: Capsule())
                                .padding(.bottom, 20)
                        }
                        .allowsHitTesting(false)
                    }
                }
                bottomBar
            }
            .navigationTitle(title)
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            #endif
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("关闭") { dismiss() } }
                ToolbarItemGroup(placement: .primaryAction) {
                    if let extraToolbarItems {
                        extraToolbarItems()
                    } else {
                        #if canImport(AVFoundation)
                        Button {
                            speechReader.toggle(
                                webView: host.webView,
                                currentURL: controller.currentURL,
                                fallbackTitle: title,
                                onBizListenArticle: bridgeActions.onBizListenArticle
                            )
                        } label: {
                            Image(systemName: speechReader.isSpeaking ? "speaker.slash.fill" : "headphones")
                        }
                        #endif
                        if let onMinimize = bridgeActions.onMinimize {
                            Button {
                                onMinimize(controller.currentURL, title)
                                dismiss()
                            } label: {
                                Image(systemName: "rectangle.stack.badge.plus")
                            }
                        }
                    }
                    Menu {
                        if OfficialArticle.accepts(controller.currentURL) {
                            Button { readArticle() } label: { Label("阅读模式", systemImage: "book.pages") }
                                .disabled(reading || controller.isLoading)
                        }
                        #if canImport(AVFoundation)
                        Button {
                            speechReader.toggle(
                                webView: host.webView,
                                currentURL: controller.currentURL,
                                fallbackTitle: title,
                                onBizListenArticle: bridgeActions.onBizListenArticle
                            )
                        } label: {
                            Label(speechReader.isSpeaking ? "停止朗读" : "听全文",
                                  systemImage: speechReader.isSpeaking ? "speaker.slash" : "headphones")
                        }
                        #endif
                        Button {
                            showSearchBar.toggle()
                            if !showSearchBar { clearSearch() }
                        } label: { Label("搜索页面内容", systemImage: "doc.text.magnifyingglass") }
                        Button { showFontSheet = true } label: { Label("调整字体大小", systemImage: "textformat.size") }
                        if bridgeActions.onWebTranslateH5 != nil || bridgeActions.onTranslateTexts != nil {
                            Button {
                                Task { await toggleTranslation() }
                            } label: {
                                Label(translationMenuTitle, systemImage: "character.book.closed")
                            }
                            .disabled(controller.isTranslating)
                        }
                        if !controller.optionMenuHidden {
                            if let onShareChat = bridgeActions.onShareToChat {
                                Button {
                                    onShareChat(shareTitle, shareDescription, shareAddress, shareThumbURL)
                                } label: { Label("转发给好友", systemImage: "arrowshape.turn.up.right") }
                            }
                            if let onShareMoments = bridgeActions.onShareToMoments {
                                Button {
                                    onShareMoments(shareTitle, shareDescription, shareAddress, shareThumbURL)
                                } label: { Label("分享到朋友圈", systemImage: "circle.hexagongrid") }
                            }
                            if let onSave = bridgeActions.onSaveFavorite {
                                Button {
                                    Task {
                                        let msg = await onSave(shareTitle, shareAddress)
                                        controller.showToast(msg ?? "已收藏")
                                    }
                                } label: { Label("收藏", systemImage: "star") }
                            }
                            if let onMinimize = bridgeActions.onMinimize {
                                Button {
                                    onMinimize(controller.currentURL, title)
                                    dismiss()
                                } label: { Label("浮窗", systemImage: "rectangle.stack.badge.plus") }
                            }
                            ShareLink(item: shareAddress)
                            Button { copyLink() } label: { Label("复制链接", systemImage: "link") }
                        }
                        Button { controller.reload() } label: { Label("刷新", systemImage: "arrow.clockwise") }
                        Button { controller.reauthenticate() } label: {
                            Label("重新获取微信身份", systemImage: "person.crop.circle.badge.checkmark")
                        }
                        Button { openURL(shareAddress) } label: { Label("在 Safari 中打开", systemImage: "safari") }
                        if !controller.authStatusText.isEmpty {
                            Text(verbatim: controller.authStatusText)
                        }
                    } label: { Image(systemName: "ellipsis.circle") }
                }
            }
        }
        .sheet(item: $article) { OfficialArticleReader(article: $0) }
        .sheet(isPresented: $showFontSheet) { fontSizeSheet }
        .alert("暂无可读正文", isPresented: $unavailable) {
            Button("返回网页", role: .cancel) {}
        } message: { Text("请确认文章已加载，或在原网页完成验证。") }
        .alert(controller.pendingDialog?.title ?? "网页提示",
               isPresented: Binding(
                   get: { controller.pendingDialog != nil },
                   set: { if !$0 { controller.pendingDialog?.cancel(); controller.pendingDialog = nil } }
               )) {
            if let dialog = controller.pendingDialog {
                if dialog.isPrompt {
                    TextField("请输入内容", text: $promptInputText)
                    Button("确定") {
                        let txt = promptInputText
                        controller.pendingDialog = nil
                        dialog.completePrompt(txt)
                    }
                    Button("取消", role: .cancel) {
                        controller.pendingDialog = nil
                        dialog.completePrompt(nil)
                    }
                } else if dialog.isConfirm {
                    Button("确定") {
                        controller.pendingDialog = nil
                        dialog.completeConfirm(true)
                    }
                    Button("取消", role: .cancel) {
                        controller.pendingDialog = nil
                        dialog.completeConfirm(false)
                    }
                } else {
                    Button("好") {
                        controller.pendingDialog = nil
                        dialog.completeAlert()
                    }
                }
            }
        } message: {
            Text(controller.pendingDialog?.message ?? "")
        }
        .alert("打开外部应用", isPresented: Binding(
            get: { controller.pendingExternalSchemeURL != nil },
            set: { if !$0 { controller.pendingExternalSchemeURL = nil } }
        )) {
            if let ext = controller.pendingExternalSchemeURL {
                Button("打开") {
                    controller.pendingExternalSchemeURL = nil
                    openURL(ext)
                }
            }
            Button("取消", role: .cancel) { controller.pendingExternalSchemeURL = nil }
        } message: {
            Text(controller.pendingExternalSchemeURL?.absoluteString ?? "")
        }
        #if os(iOS)
        .sheet(isPresented: Binding(
            get: { controller.downloadedFileURL != nil },
            set: {
                if !$0 {
                    let finishedURL = controller.downloadedFileURL
                    controller.downloadedFileURL = nil
                    WeChatWebHost.cleanupDownloadedTempFile(finishedURL)
                }
            }
        )) {
            if let fileURL = controller.downloadedFileURL {
                WeChatWebActivityShareSheet(itemURL: fileURL)
            }
        }
        #endif
        .onChange(of: controller.pendingDialog?.id) { _, _ in
            promptInputText = controller.pendingDialog?.initialPromptText ?? ""
        }
        .onChange(of: controller.currentURL) { _, _ in
            article = nil
            #if canImport(AVFoundation)
            speechReader.stop()
            #endif
        }
        .onChange(of: controller.isLoading) { _, loading in
            guard !loading, prefersReader else { return }
            prefersReader = false
            guard OfficialArticle.accepts(controller.currentURL), controller.errorMessage == nil else { return }
            readArticle()
        }
        .onChange(of: controller.shouldDismiss) { _, value in if value { dismiss() } }
        .onDisappear {
            #if canImport(AVFoundation)
            speechReader.stop()
            #endif
            host.pauseMediaPlayback()
        }
        .sheet(isPresented: Binding(get: { controller.previewInitialURL != nil },
                                    set: { if !$0 { controller.previewInitialURL = nil } })) {
            if let initial = controller.previewInitialURL {
                WeChatImagePreview(
                    urls: controller.previewImageURLs,
                    initial: initial,
                    onHandleQRCodeValue: bridgeActions.onHandleQRCodeValue
                )
            }
        }
        #if os(iOS)
        .confirmationDialog(
            "图片操作",
            isPresented: Binding(
                get: { controller.longPressedImageURL != nil },
                set: { if !$0 { controller.longPressedImageURL = nil } }
            ),
            titleVisibility: .visible
        ) {
            if let imgURL = controller.longPressedImageURL {
                Button("预览大图") {
                    let gallery = controller.longPressedImageGallery
                    controller.previewImageURLs = gallery.isEmpty ? [imgURL] : gallery
                    controller.previewInitialURL = imgURL
                    controller.longPressedImageURL = nil
                }
                Button("识别图中二维码") {
                    controller.longPressedImageURL = nil
                    Task { await detectQRCodeFromWebImage(imgURL) }
                }
                Button("保存到相册") {
                    controller.longPressedImageURL = nil
                    Task { await saveWebImageToAlbum(imgURL) }
                }
                if let onForward = bridgeActions.onForwardWebImage {
                    Button("转发给好友") {
                        controller.longPressedImageURL = nil
                        onForward(imgURL)
                    }
                }
                if let onSaveFav = bridgeActions.onSaveWebImageFavorite {
                    Button("收藏") {
                        controller.longPressedImageURL = nil
                        onSaveFav(imgURL)
                    }
                }
            }
            Button("取消", role: .cancel) { controller.longPressedImageURL = nil }
        }
        .alert(
            "识别到二维码",
            isPresented: Binding(
                get: { controller.detectedImageQRCode != nil },
                set: { if !$0 { controller.detectedImageQRCode = nil } }
            )
        ) {
            if let qr = controller.detectedImageQRCode {
                if let onHandle = bridgeActions.onHandleQRCodeValue {
                    Button("打开/处理") {
                        controller.detectedImageQRCode = nil
                        onHandle(qr)
                    }
                }
                Button("复制内容") {
                    UIPasteboard.general.string = qr
                    controller.detectedImageQRCode = nil
                    controller.showToast("已复制二维码内容")
                }
            }
            Button("取消", role: .cancel) { controller.detectedImageQRCode = nil }
        } message: {
            Text(controller.detectedImageQRCode ?? "")
        }
        #endif
    }

    private var inPageSearchBar: some View {
        HStack(spacing: 8) {
            Image(systemName: "magnifyingglass").foregroundStyle(.secondary)
            TextField("查找页面内容", text: $searchQuery)
                .textFieldStyle(.plain)
                #if os(iOS)
                .textInputAutocapitalization(.never)
                #endif
                .submitLabel(.search)
                .onSubmit { runSearch() }
                .onChange(of: searchQuery) { _, _ in runSearch() }
            if searchTotal > 0 {
                Text("\(searchIndex + 1)/\(searchTotal)")
                    .font(.caption.monospacedDigit())
                    .foregroundStyle(.secondary)
            }
            Button { stepSearch(-1) } label: { Image(systemName: "chevron.up") }
                .disabled(searchTotal == 0)
            Button { stepSearch(1) } label: { Image(systemName: "chevron.down") }
                .disabled(searchTotal == 0)
            Button {
                showSearchBar = false
                clearSearch()
            } label: { Image(systemName: "xmark.circle.fill").foregroundStyle(.secondary) }
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 8)
        .background(.bar)
    }

    private var fontSizeSheet: some View {
        NavigationStack {
            VStack(spacing: 20) {
                Text("当前字号：\(WeChatWebFontPreference.label(for: controller.fontSizeLevel))（\(WeChatWebFontPreference.scalePercent(for: controller.fontSizeLevel))%）")
                    .font(.headline)
                HStack(spacing: 12) {
                    Text("A").font(.caption)
                    Slider(
                        value: Binding(
                            get: { Double(controller.fontSizeLevel) },
                            set: { val in
                                let lvl = WeChatWebFontPreference.clamp(Int(val.rounded()))
                                if lvl != controller.fontSizeLevel {
                                    controller.fontSizeLevel = lvl
                                    WeChatWebFontPreference.save(lvl)
                                    let js = WeChatWebFontPreference.applyScript(level: lvl)
                                    host.webView.evaluateJavaScript(js, in: nil, in: .defaultClient, completionHandler: nil)
                                }
                            }
                        ),
                        in: 1...5,
                        step: 1
                    )
                    .tint(.green)
                    Text("A").font(.title2.bold())
                }
                .padding(.horizontal)
                Button("恢复标准字号") {
                    controller.fontSizeLevel = 2
                    WeChatWebFontPreference.save(2)
                    host.webView.evaluateJavaScript(WeChatWebFontPreference.applyScript(level: 2), in: nil, in: .defaultClient, completionHandler: nil)
                }
                .buttonStyle(.bordered)
                Spacer()
            }
            .padding()
            .navigationTitle("调整字体大小")
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            #endif
            .toolbar {
                ToolbarItem(placement: .confirmationAction) { Button("完成") { showFontSheet = false } }
            }
        }
        .presentationDetents([.height(230)])
    }

    private func runSearch() {
        let q = searchQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty else { clearSearch(); return }
        let script = WeChatWebPageScripts.searchHighlightScript(query: q)
        host.webView.evaluateJavaScript(script, in: nil, in: .defaultClient) { res in
            guard let raw = try? res.get() as? String,
                  let data = raw.data(using: .utf8),
                  let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Int] else { return }
            Task { @MainActor in
                searchTotal = obj["total"] ?? 0
                searchIndex = obj["index"] ?? 0
            }
        }
    }

    private func stepSearch(_ delta: Int) {
        host.webView.evaluateJavaScript(WeChatWebPageScripts.searchStepScript(delta: delta), in: nil, in: .defaultClient) { res in
            guard let raw = try? res.get() as? String,
                  let data = raw.data(using: .utf8),
                  let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Int] else { return }
            Task { @MainActor in
                searchTotal = obj["total"] ?? 0
                searchIndex = obj["index"] ?? 0
            }
        }
    }

    private func clearSearch() {
        searchQuery = ""
        searchTotal = 0
        searchIndex = 0
        host.webView.evaluateJavaScript(WeChatWebPageScripts.searchClearScript, in: nil, in: .defaultClient, completionHandler: nil)
    }

    private func toggleTranslation() async {
        guard bridgeActions.onWebTranslateH5 != nil || bridgeActions.onTranslateTexts != nil else { return }
        switch controller.translationMode {
        case .original:
            controller.isTranslating = true
            defer { controller.isTranslating = false }
            controller.showToast("正在翻译网页…")
            let raw: String? = await withCheckedContinuation { cont in
                host.webView.evaluateJavaScript(WeChatWebPageScripts.collectTranslatableBlocksScript, in: nil, in: .defaultClient) { res in
                    cont.resume(returning: (try? res.get()) as? String)
                }
            }
            guard let data = raw?.data(using: .utf8),
                  let blocks = try? JSONDecoder().decode([String].self, from: data),
                  !blocks.isEmpty else {
                controller.showToast("当前页面暂无可翻译文本")
                return
            }
            var translated: [String]? = nil
            if let onH5 = bridgeActions.onWebTranslateH5 {
                translated = await onH5(blocks, controller.currentURL.absoluteString, "")
            }
            if (translated?.isEmpty ?? true), let onFallback = bridgeActions.onTranslateTexts {
                translated = await onFallback(blocks)
            }
            guard let translated, !translated.isEmpty else {
                controller.showToast("翻译失败，请稍后重试")
                return
            }
            controller.cachedTranslations = translated
            let applyJS = WeChatWebPageScripts.applyBilingualTranslationsScript(translated)
            host.webView.evaluateJavaScript(applyJS, in: nil, in: .defaultClient, completionHandler: nil)
            controller.translationMode = .bilingual
            controller.isTranslated = true
            controller.showToast("已开启双语对照")

        case .bilingual:
            let translated = controller.cachedTranslations
            guard !translated.isEmpty else {
                host.webView.evaluateJavaScript(WeChatWebPageScripts.restoreOriginalScript, in: nil, in: .defaultClient, completionHandler: nil)
                controller.translationMode = .original
                controller.isTranslated = false
                return
            }
            let applyJS = WeChatWebPageScripts.applyTranslationsScript(translated)
            host.webView.evaluateJavaScript(applyJS, in: nil, in: .defaultClient, completionHandler: nil)
            controller.translationMode = .translatedOnly
            controller.isTranslated = true
            controller.showToast("已切换为仅显示译文")

        case .translatedOnly:
            host.webView.evaluateJavaScript(WeChatWebPageScripts.restoreOriginalScript, in: nil, in: .defaultClient, completionHandler: nil)
            controller.translationMode = .original
            controller.isTranslated = false
            controller.cachedTranslations = []
            controller.showToast("已还原原文")
        }
    }

    #if os(iOS)
    private func saveWebImageToAlbum(_ url: URL) async {
        guard let data = try? await URLSession.shared.data(from: url).0,
              let image = UIImage(data: data) else {
            controller.showToast("图片加载失败")
            return
        }
        let status = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
        guard status == .authorized || status == .limited else {
            controller.showToast("未获得相册写入权限")
            return
        }
        do {
            try await PHPhotoLibrary.shared().performChanges {
                PHAssetChangeRequest.creationRequestForAsset(from: image)
            }
            controller.showToast("已保存到相册")
        } catch {
            controller.showToast("保存失败")
        }
    }

    private func detectQRCodeFromWebImage(_ url: URL) async {
        guard let data = try? await URLSession.shared.data(from: url).0,
              let cg = UIImage(data: data)?.cgImage else {
            controller.showToast("无法读取图片")
            return
        }
        let found: String? = await Task.detached(priority: .userInitiated) {
            let request = VNDetectBarcodesRequest()
            let handler = VNImageRequestHandler(cgImage: cg, options: [:])
            try? handler.perform([request])
            return request.results?.first?.payloadStringValue?.trimmingCharacters(in: .whitespacesAndNewlines)
        }.value
        if let found, !found.isEmpty {
            controller.detectedImageQRCode = found
        } else {
            controller.showToast("图中未识别到二维码")
        }
    }
    #endif

    private var bottomBar: some View {
        HStack {
            Button { controller.goBack() } label: { Image(systemName: "chevron.backward") }
                .disabled(!controller.canGoBack)
            Button { controller.goForward() } label: { Image(systemName: "chevron.forward") }
                .disabled(!controller.canGoForward)
            Spacer()
            HStack(spacing: 4) {
                if controller.isAuthenticated {
                    Image(systemName: "person.crop.circle.badge.checkmark").foregroundStyle(.green)
                    Text(verbatim: controller.authAccountLabel ?? "微信身份")
                } else {
                    Image(systemName: "globe")
                    Text(verbatim: controller.currentURL.host() ?? "")
                }
            }
            .font(.footnote)
            .lineLimit(1)
            .padding(.horizontal, 10).padding(.vertical, 5)
            .background(.thinMaterial, in: Capsule())
            .onTapGesture { if !controller.isAuthenticated { controller.reauthenticate() } }
            Spacer()
            if controller.isLoading {
                Button { controller.stopLoading() } label: { Image(systemName: "xmark") }
            } else {
                Button { controller.reload() } label: { Image(systemName: "arrow.clockwise") }
            }
        }
        .padding(.horizontal)
        .frame(minHeight: 44)
        .background(.bar)
    }

    private var isWeixin110Page: Bool {
        let hostName = (controller.currentURL.host ?? "").lowercased()
        return hostName == "weixin110.qq.com" || hostName.hasSuffix(".weixin110.qq.com") || hostName == "weixin110.wechat.com"
    }

    private var shareAddress: URL {
        controller.scrapedShareLink
            ?? controller.resolvedShareURL
            ?? OfficialArticle.publicLink(controller.currentURL)
            ?? controller.currentURL
    }

    private func readArticle() {
        let url = controller.currentURL
        guard !reading, !controller.isLoading, OfficialArticle.accepts(url), host.webView.url == url else { return }
        reading = true
        Task { @MainActor in
            defer { reading = false }
            let value: String? = await withCheckedContinuation { continuation in
                host.webView.evaluateJavaScript(OfficialArticle.visitor, in: nil, in: .defaultClient) { result in
                    continuation.resume(returning: (try? result.get()) as? String)
                }
            }
            guard controller.currentURL == url, host.webView.url == url, !controller.isLoading else { return }
            guard let text = value, let page = OfficialArticle.decode(text) else {
                unavailable = true
                return
            }
            article = page
        }
    }

    private func copyLink() {
        let text = shareAddress.absoluteString
        #if os(iOS)
        UIPasteboard.general.string = text
        #elseif os(macOS)
        NSPasteboard.general.clearContents()
        NSPasteboard.general.setString(text, forType: .string)
        #endif
        controller.showToast("已复制链接")
    }
}
#endif
