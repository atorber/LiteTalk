import Foundation
#if canImport(Network)
import Network
#endif
#if canImport(AVFoundation)
import AVFoundation
#endif
#if canImport(SwiftUI) && canImport(WebKit)
import SwiftUI
import WebKit
#endif
#if os(iOS)
import Photos
import UIKit
import Vision
#endif

/// Host-provided native integrations for the in-app WeChat browser.
public struct WeChatWebBridgeActions: Sendable {
    public var onMinimize: (@MainActor @Sendable (_ url: URL, _ title: String) -> Void)?
    public var onLaunchMiniProgram: (@MainActor @Sendable (_ appId: String?, _ username: String?, _ path: String?) -> Void)?
    public var onOpenOfficialAccount: (@MainActor @Sendable (_ username: String) -> Void)?
    public var onScanQRCode: (@MainActor @Sendable () async -> String?)?
    public var onTranslateTexts: (@MainActor @Sendable (_ texts: [String]) async -> [String]?)?
    public var onSaveFavorite: (@MainActor @Sendable (_ title: String, _ url: URL) async -> String?)?
    public var onHandleQRCodeValue: (@MainActor @Sendable (_ value: String) -> Void)?
    public var onWebTranslateH5: (@MainActor @Sendable (_ texts: [String], _ url: String, _ targetLang: String) async -> [String]?)?
    public var onBizListenArticle: (@MainActor @Sendable (_ url: URL) async -> (audioURL: URL?, title: String?)?)?
    public var onShareToChat: (@MainActor @Sendable (_ title: String, _ desc: String, _ url: URL, _ thumbURL: String?) -> Void)?
    public var onShareToMoments: (@MainActor @Sendable (_ title: String, _ desc: String, _ url: URL, _ thumbURL: String?) -> Void)?
    public var onForwardWebImage: (@MainActor @Sendable (_ url: URL) -> Void)?
    public var onSaveWebImageFavorite: (@MainActor @Sendable (_ url: URL) -> Void)?

    public init(
        onMinimize: (@MainActor @Sendable (_ url: URL, _ title: String) -> Void)? = nil,
        onLaunchMiniProgram: (@MainActor @Sendable (_ appId: String?, _ username: String?, _ path: String?) -> Void)? = nil,
        onOpenOfficialAccount: (@MainActor @Sendable (_ username: String) -> Void)? = nil,
        onScanQRCode: (@MainActor @Sendable () async -> String?)? = nil,
        onTranslateTexts: (@MainActor @Sendable (_ texts: [String]) async -> [String]?)? = nil,
        onSaveFavorite: (@MainActor @Sendable (_ title: String, _ url: URL) async -> String?)? = nil,
        onHandleQRCodeValue: (@MainActor @Sendable (_ value: String) -> Void)? = nil,
        onWebTranslateH5: (@MainActor @Sendable (_ texts: [String], _ url: String, _ targetLang: String) async -> [String]?)? = nil,
        onBizListenArticle: (@MainActor @Sendable (_ url: URL) async -> (audioURL: URL?, title: String?)?)? = nil,
        onShareToChat: (@MainActor @Sendable (_ title: String, _ desc: String, _ url: URL, _ thumbURL: String?) -> Void)? = nil,
        onShareToMoments: (@MainActor @Sendable (_ title: String, _ desc: String, _ url: URL, _ thumbURL: String?) -> Void)? = nil,
        onForwardWebImage: (@MainActor @Sendable (_ url: URL) -> Void)? = nil,
        onSaveWebImageFavorite: (@MainActor @Sendable (_ url: URL) -> Void)? = nil
    ) {
        self.onMinimize = onMinimize
        self.onLaunchMiniProgram = onLaunchMiniProgram
        self.onOpenOfficialAccount = onOpenOfficialAccount
        self.onScanQRCode = onScanQRCode
        self.onTranslateTexts = onTranslateTexts
        self.onSaveFavorite = onSaveFavorite
        self.onHandleQRCodeValue = onHandleQRCodeValue
        self.onWebTranslateH5 = onWebTranslateH5
        self.onBizListenArticle = onBizListenArticle
        self.onShareToChat = onShareToChat
        self.onShareToMoments = onShareToMoments
        self.onForwardWebImage = onForwardWebImage
        self.onSaveWebImageFavorite = onSaveWebImageFavorite
    }
}

/// 3-state translation display mode for in-app web pages.
public enum WeChatWebTranslationMode: Int, Sendable, Equatable {
    case original = 0
    case bilingual = 1
    case translatedOnly = 2
}

/// Persistent 5-step webpage font preference matching WeChat's `menu:setfont` (1...5, default 2).
public enum WeChatWebFontPreference {
    private static let key = "xm.webview.fontSizeLevel"
    private static let percents = [88, 100, 112, 125, 140]
    private static let labels = ["较小", "标准", "偏大", "大号", "超大"]

    public static func clamp(_ level: Int) -> Int {
        min(5, max(1, level))
    }

    public static func load() -> Int {
        guard UserDefaults.standard.object(forKey: key) != nil else { return 2 }
        return clamp(UserDefaults.standard.integer(forKey: key))
    }

    public static func save(_ level: Int) {
        UserDefaults.standard.set(clamp(level), forKey: key)
    }

    public static func scalePercent(for level: Int) -> Int {
        percents[clamp(level) - 1]
    }

    public static func label(for level: Int) -> String {
        labels[clamp(level) - 1]
    }

    public static func applyScript(level: Int) -> String {
        let clamped = clamp(level)
        let pct = scalePercent(for: clamped)
        let zoomStr = pct == 100 ? "" : String(format: "%.2f", Double(pct) / 100.0)
        return """
        (function () {
          window.__xiaomei_font_level = \(clamped);
          if (document.documentElement) {
            document.documentElement.style.webkitTextSizeAdjust = \(pct == 100 ? "\"\"" : "\"\(pct)%\"");
          }
          if (document.body) {
            document.body.style.zoom = "\(zoomStr)";
          }
          if (typeof window.__xiaomeiDispatchBridgeEvent === "function") {
            window.__xiaomeiDispatchBridgeEvent("menu:setfont", { fontSize: \(clamped), fontScale: "\(pct)%" });
          }
        })();
        """
    }
}

/// Lightweight network path monitor so User-Agent and `getNetworkType` reflect real connectivity.
public final class WeChatWebNetworkMonitor: @unchecked Sendable {
    public static let shared = WeChatWebNetworkMonitor()

    private let lock = NSLock()
    private var _jsType = "wifi"
    private var _uaType = "WIFI"
    #if canImport(Network)
    private let monitor = NWPathMonitor()
    private let queue = DispatchQueue(label: "xiaomei.webview.network", qos: .utility)
    #endif

    private init() {
        #if canImport(Network)
        monitor.pathUpdateHandler = { [weak self] path in
            let js: String
            let ua: String
            if path.status != .satisfied {
                js = "none"
                ua = "NON"
            } else if path.usesInterfaceType(.wifi) || path.usesInterfaceType(.wiredEthernet) {
                js = "wifi"
                ua = "WIFI"
            } else if path.usesInterfaceType(.cellular) {
                js = "wwan"
                ua = "4G"
            } else {
                js = "wifi"
                ua = "WIFI"
            }
            self?.lock.withLock {
                self?._jsType = js
                self?._uaType = ua
            }
        }
        monitor.start(queue: queue)
        #endif
    }

    public var jsNetworkType: String { lock.withLock { _jsType } }
    public var uaNetType: String { lock.withLock { _uaType } }
}

/// Single-shot completion wrapper for `WKUIDelegate` JavaScript dialogs so WebKit never crashes on duplicate/dropped completions.
@MainActor
public final class WeChatWebJSDialog: Identifiable {
    public enum Kind {
        case alert(message: String, handler: @MainActor () -> Void)
        case confirm(message: String, handler: @MainActor (Bool) -> Void)
        case prompt(prompt: String, defaultText: String, handler: @MainActor (String?) -> Void)
    }

    public let id = UUID()
    private let kind: Kind
    private var completed = false

    public init(alert message: String, handler: @escaping @MainActor () -> Void) {
        kind = .alert(message: message, handler: handler)
    }

    public init(confirm message: String, handler: @escaping @MainActor (Bool) -> Void) {
        kind = .confirm(message: message, handler: handler)
    }

    public init(prompt: String, defaultText: String?, handler: @escaping @MainActor (String?) -> Void) {
        kind = .prompt(prompt: prompt, defaultText: defaultText ?? "", handler: handler)
    }

    public var title: String {
        switch kind {
        case .alert: return "网页提示"
        case .confirm: return "网页确认"
        case .prompt: return "网页输入"
        }
    }

    public var message: String {
        switch kind {
        case .alert(let m, _), .confirm(let m, _), .prompt(let m, _, _): return m
        }
    }

    public var isAlert: Bool {
        if case .alert = kind { return true }
        return false
    }

    public var isConfirm: Bool {
        if case .confirm = kind { return true }
        return false
    }

    public var isPrompt: Bool {
        if case .prompt = kind { return true }
        return false
    }

    public var initialPromptText: String {
        if case .prompt(_, let text, _) = kind { return text }
        return ""
    }

    public func completeAlert() {
        guard !completed, case .alert(_, let handler) = kind else { return }
        completed = true
        handler()
    }

    public func completeConfirm(_ confirmed: Bool) {
        guard !completed, case .confirm(_, let handler) = kind else { return }
        completed = true
        handler(confirmed)
    }

    public func completePrompt(_ text: String?) {
        guard !completed, case .prompt(_, _, let handler) = kind else { return }
        completed = true
        handler(text)
    }

    public func cancel() {
        switch kind {
        case .alert: completeAlert()
        case .confirm: completeConfirm(false)
        case .prompt: completePrompt(nil)
        }
    }
}

/// DOM JavaScript snippets for in-page search, metadata scraping, and block translation.
public enum WeChatWebPageScripts {
    private static func jsonLiteral(_ value: Any) -> String {
        guard let data = try? JSONSerialization.data(withJSONObject: value, options: []),
              let text = String(data: data, encoding: .utf8) else { return "null" }
        return text
    }

    public static let extractTextBlocksForSpeech = #"""
    (function () {
      try {
        var root = document.getElementById("js_content") || document.querySelector("article") || document.querySelector("main") || document.body;
        if (!root) { return JSON.stringify([]); }
        var seen = new Set();
        var blocks = [];
        var totalLen = 0;
        var nodes = root.querySelectorAll("h1, h2, h3, h4, p, li, blockquote, pre");
        for (var i = 0; i < nodes.length && totalLen < 14000; i++) {
          var el = nodes[i];
          if (el.closest("script,style,noscript,nav,footer")) { continue; }
          var style = window.getComputedStyle(el);
          if (style && (style.display === "none" || style.visibility === "hidden")) { continue; }
          var txt = (el.innerText || "").replace(/\s+/g, " ").trim();
          if (txt.length < 2 || seen.has(txt)) { continue; }
          seen.add(txt);
          blocks.push(txt);
          totalLen += txt.length;
        }
        if (blocks.length === 0) {
          var fallback = (root.innerText || "").replace(/\s+/g, " ").trim().slice(0, 8000);
          if (fallback.length > 0) { blocks.push(fallback); }
        }
        return JSON.stringify(blocks);
      } catch (e) { return JSON.stringify([]); }
    })();
    """#

    public static let extractMetadataScript = #"""
    (function () {
      try {
        var meta = function (name) {
          var el = document.querySelector('meta[property="' + name + '"]') || document.querySelector('meta[name="' + name + '"]');
          return el ? (el.getAttribute("content") || "").trim() : "";
        };
        var canonical = document.querySelector('link[rel="canonical"]');
        var rawImg = meta("og:image") || meta("twitter:image") || "";
        var absImg = "";
        if (rawImg) {
          try { absImg = new URL(rawImg, location.href).href; } catch (e) { absImg = rawImg; }
        }
        return JSON.stringify({
          title: meta("og:title") || meta("twitter:title") || document.title || "",
          desc: meta("og:description") || meta("description") || "",
          image: absImg,
          url: meta("og:url") || (canonical ? (canonical.getAttribute("href") || "").trim() : "")
        });
      } catch (e) { return "{}"; }
    })();
    """#

    public static let searchClearScript = #"""
    (function () {
      try {
        var marks = document.querySelectorAll("mark[data-xm-find]");
        for (var i = 0; i < marks.length; i++) {
          var m = marks[i];
          var p = m.parentNode;
          if (p) {
            p.replaceChild(document.createTextNode(m.textContent || ""), m);
            p.normalize();
          }
        }
        window.__xmFindIndex = 0;
        return JSON.stringify({ total: 0, index: 0 });
      } catch (e) { return JSON.stringify({ total: 0, index: 0 }); }
    })();
    """#

    public static func searchHighlightScript(query: String) -> String {
        let qLiteral = jsonLiteral([query])
        return """
        (function () {
          try {
            \(searchClearScript)
            var arr = \(qLiteral);
            var q = (arr && arr[0] || "").trim();
            if (!q) { return JSON.stringify({ total: 0, index: 0 }); }
            if (!document.getElementById("xm-find-style")) {
              var st = document.createElement("style");
              st.id = "xm-find-style";
              st.textContent = "mark[data-xm-find]{background:#ffe066;color:#111;border-radius:2px;padding:0 1px;} mark[data-xm-find='active']{background:#ff922b;color:#fff;}";
              (document.head || document.documentElement).appendChild(st);
            }
            var ql = q.toLowerCase();
            var walker = document.createTreeWalker(document.body || document.documentElement, NodeFilter.SHOW_TEXT, null);
            var textNodes = [];
            var node;
            while ((node = walker.nextNode())) {
              if (!node.nodeValue || node.nodeValue.length === 0) { continue; }
              var p = node.parentElement;
              if (!p || p.closest("script,style,noscript,textarea,input,mark[data-xm-find]")) { continue; }
              var cs = window.getComputedStyle(p);
              if (cs && (cs.display === "none" || cs.visibility === "hidden")) { continue; }
              if (node.nodeValue.toLowerCase().indexOf(ql) !== -1) { textNodes.push(node); }
            }
            var count = 0;
            for (var i = 0; i < textNodes.length && count < 300; i++) {
              var tn = textNodes[i];
              var text = tn.nodeValue;
              var lower = text.toLowerCase();
              var frag = document.createDocumentFragment();
              var pos = 0;
              while (count < 300) {
                var hit = lower.indexOf(ql, pos);
                if (hit === -1) { break; }
                if (hit > pos) { frag.appendChild(document.createTextNode(text.slice(pos, hit))); }
                var mark = document.createElement("mark");
                mark.setAttribute("data-xm-find", count === 0 ? "active" : "1");
                mark.textContent = text.slice(hit, hit + q.length);
                frag.appendChild(mark);
                count++;
                pos = hit + q.length;
              }
              if (pos < text.length) { frag.appendChild(document.createTextNode(text.slice(pos))); }
              if (tn.parentNode) { tn.parentNode.replaceChild(frag, tn); }
            }
            window.__xmFindIndex = 0;
            var first = document.querySelector("mark[data-xm-find='active']");
            if (first && first.scrollIntoView) { first.scrollIntoView({ behavior: "smooth", block: "center" }); }
            return JSON.stringify({ total: count, index: 0 });
          } catch (e) { return JSON.stringify({ total: 0, index: 0 }); }
        })();
        """
    }

    public static func searchStepScript(delta: Int) -> String {
        """
        (function () {
          try {
            var marks = document.querySelectorAll("mark[data-xm-find]");
            var total = marks.length;
            if (total === 0) { return JSON.stringify({ total: 0, index: 0 }); }
            var cur = typeof window.__xmFindIndex === "number" ? window.__xmFindIndex : 0;
            if (marks[cur]) { marks[cur].setAttribute("data-xm-find", "1"); }
            var next = ((cur + (\(delta))) % total + total) % total;
            window.__xmFindIndex = next;
            marks[next].setAttribute("data-xm-find", "active");
            if (marks[next].scrollIntoView) { marks[next].scrollIntoView({ behavior: "smooth", block: "center" }); }
            return JSON.stringify({ total: total, index: next });
          } catch (e) { return JSON.stringify({ total: 0, index: 0 }); }
        })();
        """
    }

    public static let collectTranslatableBlocksScript = #"""
    (function () {
      try {
        window.__xmOrigTexts = window.__xmOrigTexts || {};
        var root = document.getElementById("js_content") || document.querySelector("article") || document.body;
        if (!root) { return JSON.stringify([]); }
        var blocks = [];
        var candidates = root.querySelectorAll("h1,h2,h3,h4,p,li,blockquote,figcaption");
        if (candidates.length < 3) { candidates = root.querySelectorAll("div,span,p,h1,h2,h3,a"); }
        var id = 0;
        for (var i = 0; i < candidates.length && blocks.length < 50; i++) {
          var el = candidates[i];
          if (el.closest("script,style,noscript,code,pre")) { continue; }
          if (el.querySelector("h1,h2,h3,h4,p,li,blockquote,div")) { continue; }
          var cs = window.getComputedStyle(el);
          if (cs && (cs.display === "none" || cs.visibility === "hidden")) { continue; }
          var txt = (el.innerText || "").replace(/\s+/g, " ").trim();
          if (txt.length < 2 || txt.length > 600) { continue; }
          var key = String(id);
          if (!(key in window.__xmOrigTexts)) { window.__xmOrigTexts[key] = el.innerText; }
          el.setAttribute("data-xm-tr-id", key);
          blocks.push(txt);
          id++;
        }
        return JSON.stringify(blocks);
      } catch (e) { return JSON.stringify([]); }
    })();
    """#

    public static func applyBilingualTranslationsScript(_ translations: [String]) -> String {
        let lit = jsonLiteral(translations)
        return """
        (function () {
          try {
            var oldBlocks = document.querySelectorAll("[data-xm-tr-block]");
            for (var j = 0; j < oldBlocks.length; j++) {
              if (oldBlocks[j].parentNode) { oldBlocks[j].parentNode.removeChild(oldBlocks[j]); }
            }
            var map = window.__xmOrigTexts || {};
            var arr = \(lit);
            for (var i = 0; i < arr.length; i++) {
              var el = document.querySelector('[data-xm-tr-id="' + i + '"]');
              if (!el) { continue; }
              var key = String(i);
              if (key in map && el.innerText !== map[key]) {
                el.innerText = map[key];
              }
              var tr = typeof arr[i] === "string" ? arr[i].trim() : "";
              if (!tr || tr === (el.innerText || "").trim()) { continue; }
              var box = document.createElement("div");
              box.setAttribute("data-xm-tr-block", "1");
              box.className = "xm-tr-bilingual";
              box.style.cssText = "margin:4px 0 8px 0;padding:4px 8px;border-left:2px solid #07C160;color:#576B95;font-size:0.92em;line-height:1.45;background:rgba(7,193,96,0.06);border-radius:4px;";
              box.textContent = tr;
              el.insertAdjacentElement("afterend", box);
            }
          } catch (e) {}
        })();
        """
    }

    public static func applyTranslationsScript(_ translations: [String]) -> String {
        let lit = jsonLiteral(translations)
        return """
        (function () {
          try {
            var oldBlocks = document.querySelectorAll("[data-xm-tr-block]");
            for (var j = 0; j < oldBlocks.length; j++) {
              if (oldBlocks[j].parentNode) { oldBlocks[j].parentNode.removeChild(oldBlocks[j]); }
            }
            var arr = \(lit);
            for (var i = 0; i < arr.length; i++) {
              var el = document.querySelector('[data-xm-tr-id="' + i + '"]');
              if (el && typeof arr[i] === "string" && arr[i].length > 0) {
                el.innerText = arr[i];
              }
            }
          } catch (e) {}
        })();
        """
    }

    public static let restoreOriginalScript = #"""
    (function () {
      try {
        var oldBlocks = document.querySelectorAll("[data-xm-tr-block]");
        for (var j = 0; j < oldBlocks.length; j++) {
          if (oldBlocks[j].parentNode) { oldBlocks[j].parentNode.removeChild(oldBlocks[j]); }
        }
        var map = window.__xmOrigTexts || {};
        var els = document.querySelectorAll("[data-xm-tr-id]");
        for (var i = 0; i < els.length; i++) {
          var k = els[i].getAttribute("data-xm-tr-id");
          if (k && (k in map)) { els[i].innerText = map[k]; }
          els[i].removeAttribute("data-xm-tr-id");
        }
        delete window.__xmOrigTexts;
      } catch (e) {}
    })();
    """#
}

#if canImport(SwiftUI) && canImport(WebKit) && canImport(AVFoundation)
/// Extracts real page text blocks (or streams Official Account audio) and reads them sequentially with proper end-of-playback state sync.
@Observable
@MainActor
public final class WeChatWebSpeechReader: NSObject, AVSpeechSynthesizerDelegate {
    public private(set) var isSpeaking = false
    public private(set) var currentAudioTitle: String?
    @ObservationIgnored private let synthesizer = AVSpeechSynthesizer()
    @ObservationIgnored private var remainingUtterances = 0
    @ObservationIgnored private var audioPlayer: AVPlayer?
    @ObservationIgnored nonisolated(unsafe) private var playerEndObserver: NSObjectProtocol?
    @ObservationIgnored nonisolated(unsafe) private var playerFailObserver: NSObjectProtocol?
    @ObservationIgnored private var activeToggleID = UUID()

    public override init() {
        super.init()
        synthesizer.delegate = self
    }

    deinit {
        if let obs = playerEndObserver {
            NotificationCenter.default.removeObserver(obs)
        }
        if let obs = playerFailObserver {
            NotificationCenter.default.removeObserver(obs)
        }
    }

    public func toggle(webView: WKWebView, fallbackTitle: String) {
        if isSpeaking {
            stop()
        } else {
            speak(from: webView, fallbackTitle: fallbackTitle)
        }
    }

    public func toggle(
        webView: WKWebView,
        currentURL: URL,
        fallbackTitle: String,
        onBizListenArticle: (@MainActor @Sendable (_ url: URL) async -> (audioURL: URL?, title: String?)?)?
    ) {
        if isSpeaking {
            stop()
            return
        }
        let isMPArticle = currentURL.host?.lowercased().contains("mp.weixin.qq.com") == true
        guard isMPArticle, let onBizListenArticle else {
            speak(from: webView, fallbackTitle: fallbackTitle)
            return
        }
        stop()
        isSpeaking = true
        let token = UUID()
        activeToggleID = token
        Task { @MainActor [weak self] in
            guard let self else { return }
            let resolved = await onBizListenArticle(currentURL)
            guard self.isSpeaking, self.activeToggleID == token else { return }
            if let audioURL = resolved?.audioURL {
                self.playStream(url: audioURL, title: resolved?.title ?? fallbackTitle)
            } else {
                self.speak(from: webView, fallbackTitle: fallbackTitle)
            }
        }
    }

    private func playStream(url: URL, title: String) {
        #if os(iOS)
        try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .spokenAudio, options: [.duckOthers])
        try? AVAudioSession.sharedInstance().setActive(true)
        #endif
        let item = AVPlayerItem(url: url)
        let player = AVPlayer(playerItem: item)
        let nc = NotificationCenter.default
        if let obs = playerEndObserver {
            nc.removeObserver(obs)
            playerEndObserver = nil
        }
        if let obs = playerFailObserver {
            nc.removeObserver(obs)
            playerFailObserver = nil
        }
        audioPlayer = player
        currentAudioTitle = title
        playerEndObserver = nc.addObserver(forName: .AVPlayerItemDidPlayToEndTime, object: item, queue: .main) { [weak self] _ in
            Task { @MainActor [weak self] in
                self?.stop()
            }
        }
        playerFailObserver = nc.addObserver(forName: .AVPlayerItemFailedToPlayToEndTime, object: item, queue: .main) { [weak self] _ in
            Task { @MainActor [weak self] in
                self?.stop()
            }
        }
        player.play()
    }

    public func speak(from webView: WKWebView, fallbackTitle: String) {
        stop()
        isSpeaking = true
        let token = UUID()
        activeToggleID = token
        Task { @MainActor [weak self] in
            guard let self else { return }
            let raw: String? = await withCheckedContinuation { cont in
                webView.evaluateJavaScript(WeChatWebPageScripts.extractTextBlocksForSpeech, in: nil, in: .defaultClient) { res in
                    cont.resume(returning: (try? res.get()) as? String)
                }
            }
            guard isSpeaking, activeToggleID == token else { return }
            let blocks: [String]
            if let data = raw?.data(using: .utf8),
               let parsed = try? JSONDecoder().decode([String].self, from: data),
               !parsed.isEmpty {
                blocks = parsed
            } else {
                blocks = [fallbackTitle.isEmpty ? "当前页面暂无可朗读文本" : fallbackTitle]
            }
            let chunks = Self.splitChunks(blocks)
            guard !chunks.isEmpty else {
                isSpeaking = false
                return
            }
            #if os(iOS)
            try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .spokenAudio, options: [.duckOthers])
            try? AVAudioSession.sharedInstance().setActive(true)
            #endif
            remainingUtterances = chunks.count
            for chunk in chunks {
                let utt = AVSpeechUtterance(string: chunk)
                let hasCJK = chunk.unicodeScalars.contains { (0x4E00...0x9FFF).contains($0.value) }
                utt.voice = AVSpeechSynthesisVoice(language: hasCJK ? "zh-CN" : "en-US")
                synthesizer.speak(utt)
            }
        }
    }

    public func stop() {
        activeToggleID = UUID()
        remainingUtterances = 0
        if let player = audioPlayer {
            player.pause()
            audioPlayer = nil
        }
        if let obs = playerEndObserver {
            NotificationCenter.default.removeObserver(obs)
            playerEndObserver = nil
        }
        if let obs = playerFailObserver {
            NotificationCenter.default.removeObserver(obs)
            playerFailObserver = nil
        }
        currentAudioTitle = nil
        if synthesizer.isSpeaking || synthesizer.isPaused {
            synthesizer.stopSpeaking(at: .immediate)
        }
        isSpeaking = false
    }

    private static func splitChunks(_ blocks: [String]) -> [String] {
        var out: [String] = []
        for block in blocks {
            var remaining = block.trimmingCharacters(in: .whitespacesAndNewlines)
            while remaining.count > 260 {
                let idx = remaining.index(remaining.startIndex, offsetBy: 260)
                out.append(String(remaining[..<idx]))
                remaining = String(remaining[idx...])
            }
            if !remaining.isEmpty {
                out.append(remaining)
            }
        }
        return out
    }

    nonisolated public func speechSynthesizer(_ synthesizer: AVSpeechSynthesizer, didFinish utterance: AVSpeechUtterance) {
        Task { @MainActor [weak self] in
            guard let self, isSpeaking else { return }
            remainingUtterances = max(0, remainingUtterances - 1)
            if remainingUtterances == 0 {
                isSpeaking = false
            }
        }
    }

    nonisolated public func speechSynthesizer(_ synthesizer: AVSpeechSynthesizer, didCancel utterance: AVSpeechUtterance) {
        Task { @MainActor [weak self] in
            guard let self else { return }
            remainingUtterances = 0
            isSpeaking = false
        }
    }
}
#endif

#if canImport(SwiftUI) && canImport(WebKit)
/// Zoomable image gallery with album save and Vision QR code detection.
struct WeChatImagePreview: View {
    let urls: [URL]
    let initial: URL
    var onHandleQRCodeValue: (@MainActor @Sendable (String) -> Void)? = nil

    @Environment(\.dismiss) private var dismiss
    @State private var currentURL: URL
    @State private var notice: String?
    @State private var detectedQR: String?
    @State private var scanningQR = false

    init(urls: [URL], initial: URL, onHandleQRCodeValue: (@MainActor @Sendable (String) -> Void)? = nil) {
        self.urls = urls
        self.initial = initial
        self.onHandleQRCodeValue = onHandleQRCodeValue
        _currentURL = State(initialValue: initial)
    }

    private var currentIndex: Int {
        urls.firstIndex(of: currentURL) ?? 0
    }

    var body: some View {
        NavigationStack {
            ZStack(alignment: .bottom) {
                ScrollViewReader { proxy in
                    ScrollView(.horizontal) {
                        LazyHStack(spacing: 0) {
                            ForEach(urls, id: \.self) { url in
                                ZoomablePreviewImage(url: url)
                                    .containerRelativeFrame(.horizontal)
                                    .id(url)
                            }
                        }
                        .scrollTargetLayout()
                    }
                    .scrollTargetBehavior(.paging)
                    .scrollPosition(id: Binding(
                        get: { Optional(currentURL) },
                        set: { if let next = $0 { currentURL = next } }
                    ))
                    .onAppear { proxy.scrollTo(initial) }
                }

                if let notice {
                    Text(notice)
                        .font(.caption.weight(.medium))
                        .foregroundStyle(.white)
                        .padding(.horizontal, 14)
                        .padding(.vertical, 8)
                        .background(.black.opacity(0.75), in: Capsule())
                        .padding(.bottom, 24)
                }
            }
            .background(Color.black.ignoresSafeArea())
            .navigationTitle("\(currentIndex + 1) / \(max(1, urls.count))")
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            .toolbarColorScheme(.dark, for: .navigationBar)
            #endif
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("关闭") { dismiss() }
                }
                ToolbarItemGroup(placement: .primaryAction) {
                    #if os(iOS)
                    Button {
                        Task { await detectQRCode() }
                    } label: {
                        if scanningQR {
                            ProgressView()
                        } else {
                            Image(systemName: "qrcode.viewfinder")
                        }
                    }
                    .disabled(scanningQR)

                    Button {
                        Task { await saveToAlbum() }
                    } label: {
                        Image(systemName: "square.and.arrow.down")
                    }
                    #endif
                    ShareLink(item: currentURL)
                }
            }
            .alert("识别到二维码", isPresented: Binding(
                get: { detectedQR != nil },
                set: { if !$0 { detectedQR = nil } }
            )) {
                if let qr = detectedQR {
                    if let onHandleQRCodeValue {
                        Button("打开/处理") {
                            detectedQR = nil
                            dismiss()
                            onHandleQRCodeValue(qr)
                        }
                    }
                    #if os(iOS)
                    Button("复制内容") {
                        UIPasteboard.general.string = qr
                        detectedQR = nil
                        showNotice("已复制二维码内容")
                    }
                    #endif
                }
                Button("取消", role: .cancel) { detectedQR = nil }
            } message: {
                Text(detectedQR ?? "")
            }
        }
    }

    private func showNotice(_ text: String) {
        notice = text
        Task { @MainActor in
            try? await Task.sleep(for: .seconds(2))
            if notice == text { notice = nil }
        }
    }

    #if os(iOS)
    private func fetchImageData(_ url: URL) async -> Data? {
        guard let scheme = url.scheme?.lowercased(), scheme == "http" || scheme == "https" else { return nil }
        return try? await URLSession.shared.data(from: url).0
    }

    private func saveToAlbum() async {
        guard let data = await fetchImageData(currentURL), let image = UIImage(data: data) else {
            showNotice("图片加载失败")
            return
        }
        let status = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
        guard status == .authorized || status == .limited else {
            showNotice("未获得相册写入权限")
            return
        }
        do {
            try await PHPhotoLibrary.shared().performChanges {
                PHAssetChangeRequest.creationRequestForAsset(from: image)
            }
            showNotice("已保存到相册")
        } catch {
            showNotice("保存失败")
        }
    }

    private func detectQRCode() async {
        scanningQR = true
        defer { scanningQR = false }
        guard let data = await fetchImageData(currentURL), let cg = UIImage(data: data)?.cgImage else {
            showNotice("无法读取图片")
            return
        }
        let found: String? = await Task.detached(priority: .userInitiated) {
            let request = VNDetectBarcodesRequest()
            let handler = VNImageRequestHandler(cgImage: cg, options: [:])
            try? handler.perform([request])
            return request.results?.first?.payloadStringValue?.trimmingCharacters(in: .whitespacesAndNewlines)
        }.value
        if let found, !found.isEmpty {
            detectedQR = found
        } else {
            showNotice("图中未识别到二维码")
        }
    }
    #endif
}

private struct ZoomablePreviewImage: View {
    let url: URL
    @State private var scale: CGFloat = 1.0
    @State private var lastScale: CGFloat = 1.0

    var body: some View {
        AsyncImage(url: url) { phase in
            switch phase {
            case .success(let image):
                image
                    .resizable()
                    .scaledToFit()
                    .scaleEffect(scale)
                    .gesture(
                        MagnificationGesture()
                            .onChanged { val in
                                scale = min(4.0, max(1.0, lastScale * val))
                            }
                            .onEnded { _ in
                                lastScale = scale
                            }
                    )
                    .onTapGesture(count: 2) {
                        withAnimation(.easeInOut(duration: 0.2)) {
                            if scale > 1.2 {
                                scale = 1.0
                                lastScale = 1.0
                            } else {
                                scale = 2.5
                                lastScale = 2.5
                            }
                        }
                    }
            case .failure:
                Image(systemName: "photo")
                    .font(.largeTitle)
                    .foregroundStyle(.secondary)
            default:
                ProgressView()
                    .tint(.white)
            }
        }
    }
}

#if os(iOS)
struct WeChatWebActivityShareSheet: UIViewControllerRepresentable {
    let itemURL: URL
    func makeUIViewController(context: Context) -> UIActivityViewController {
        UIActivityViewController(activityItems: [itemURL], applicationActivities: nil)
    }
    func updateUIViewController(_ uiViewController: UIActivityViewController, context: Context) {}
}
#endif
#endif
