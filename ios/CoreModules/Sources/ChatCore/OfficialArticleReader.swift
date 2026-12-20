import Foundation

/// A local reading projection, never an authorization or cached web page.
struct OfficialArticle: Identifiable, Decodable, Sendable {
    struct Block: Decodable, Sendable {
        let kind: String
        let text: String
        let markdown: String
        let images: [URL]?
        let links: [URL]?
    }
    let title: String
    let author: String
    let account: String
    let published: String
    let blocks: [Block]
    var id: String { title }
    var markdown: String { blocks.map(\.markdown).joined(separator: "\n\n") }

    static func accepts(_ url: URL) -> Bool {
        url.absoluteString.utf8.count <= 8192 && url.scheme?.lowercased() == "https" &&
            url.host?.lowercased() == "mp.weixin.qq.com" && url.port == nil &&
            url.user == nil && url.password == nil
    }

    static func publicLink(_ url: URL) -> URL? {
        guard accepts(url), var parts = URLComponents(url: url, resolvingAgainstBaseURL: false) else { return nil }
        let keys = Set(["__biz", "mid", "idx", "sn", "chksm", "scene"])
        let keep = parts.queryItems?.filter { keys.contains($0.name) } ?? []
        parts.queryItems = keep.isEmpty ? nil : keep
        parts.fragment = nil
        return parts.url
    }

    static func decode(_ text: String) -> Self? {
        guard text.utf8.count <= 2 * 1024 * 1024,
              let page = try? JSONDecoder().decode(Self.self, from: Data(text.utf8)),
              (1...4096).contains(page.blocks.count), page.title.utf8.count <= 4096,
              page.blocks.allSatisfy({ block in
                  guard !block.text.isEmpty, !block.markdown.isEmpty else { return false }
                  let images = block.images ?? [], links = block.links ?? []
                  return images.count <= 32 && links.count <= 32 && images.allSatisfy {
                      ["mmbiz.qpic.cn", "mmbiz.qlogo.cn", "mmbiz.qpic.com"].contains($0.host?.lowercased() ?? "")
                  } && (images + links).allSatisfy {
                      $0.scheme == "https" && $0.host != nil && $0.port == nil && $0.user == nil &&
                          $0.password == nil && $0.absoluteString.utf8.count <= 4096
                  }
              }) else { return nil }
        return page
    }

    // Fixed visitor in an isolated WebKit world. Consume the existing DOM
    // without evaluating page strings, fetching resources or copying headers.
    static let visitor = #"""
    (() => {
      if (location.protocol !== "https:" || location.host !== "mp.weixin.qq.com") return "";
      const root = document.querySelector("#js_content");
      if (!root) return "";
      const blocks = [];
      let pictures = [], links = [];
      const metadata = sel => (document.querySelector(sel)?.textContent || "").trim().slice(0, 512);
      const meta = sel => (document.querySelector(sel)?.getAttribute("content") || "").trim().slice(0, 512);
      const clean = t => t.replace(/[\u0000-\u0008\u000b-\u001f\u007f\u202a-\u202e\u2066-\u2069]/g, "");
      const esc = t => t.replace(/[\\\x60*_{}\[\]()<>#~|!]/g, "\\$&");
      const skip = new Set(["SCRIPT","NOSCRIPT","STYLE","TEMPLATE","FORM","IFRAME","OBJECT","EMBED","VIDEO","AUDIO","SVG","CANVAS","BUTTON","INPUT"]);
      const block = /^(P|DIV|SECTION|ARTICLE|H[1-6]|BLOCKQUOTE|PRE|LI|TR)$/;
      let n = 0, length = 0, plain = "", md = "", kind = "P", list = [];
      function push(text, rich) {
        length += text.length + rich.length;
        if (length > 1000000) throw Error("size");
        plain += text; md += rich;
      }
      function finish() {
        const t = clean(plain).trim(), m = clean(md).trim();
        plain = ""; md = "";
        if (!t || !m) { pictures = []; links = []; return; }
        if (blocks.length >= 4096) throw Error("blocks");
        let prefix = "";
        if (/^H[1-6]$/.test(kind)) prefix = "#".repeat(+kind[1]) + " ";
        if (kind === "BLOCKQUOTE") prefix = "> ";
        if (kind === "LI") {
          const top = list[list.length-1];
          prefix = "  ".repeat(Math.max(0,list.length-1)) + (top?.ordered ? (++top.i + ". ") : "- ");
        }
        let markdown = prefix + m;
        if (kind === "PRE") markdown = t.split("\n").map(s=>"    "+s).join("\n");
        if (kind === "TR") markdown = "| " + m + " |";
        blocks.push({kind, text:t, markdown, images:pictures, links});
        pictures = []; links = [];
      }
      function safeLink(v, image=false) {
        if (!v || v.length > 4096) return "";
        try {
          const u = new URL(v, location.origin);
          if (u.protocol !== "https:" || u.port || u.username || u.password) return "";
          if (image && !["mmbiz.qpic.cn","mmbiz.qlogo.cn","mmbiz.qpic.com"].includes(u.hostname)) return "";
          for (const k of [...u.searchParams.keys()])
            if (/ticket|exportkey|token|auth|passkey|cookie|^key$|^uin$|^wxtoken$/i.test(k)) u.searchParams.delete(k);
          u.hash = "";
          return u.href.replace(/\(/g,"%28").replace(/\)/g,"%29");
        } catch { return ""; }
      }
      function walk(e, depth) {
        if (++n > 50000 || depth > 128) throw Error("depth");
        if (e.nodeType === 3) {
          if (e.length > 500000) throw Error("text");
          const t = kind === "PRE" ? e.data : e.data.replace(/\s+/g," ");
          push(t, esc(t)); return;
        }
        if (e.nodeType !== 1) return;
        const tag = e.tagName;
        if (skip.has(tag) || e.hidden || e.getAttribute("aria-hidden")==="true" ||
            e.style.display==="none" || e.style.visibility==="hidden" || e.style.opacity==="0") return;
        if (tag === "BR") { push("\n","  \n"); return; }
        if (tag === "IMG") {
          const url = safeLink(e.getAttribute("data-src") || e.getAttribute("src"), true);
          if (url && pictures.length < 32 && !pictures.includes(url)) pictures.push(url);
          const alt = clean((e.getAttribute("alt")||"图片").slice(0,256));
          push("〔"+alt+"〕", url ? "!["+esc(alt)+"]("+url+")" : esc(alt)); return;
        }
        const before = kind;
        const starts = block.test(tag) && !["PRE","LI","BLOCKQUOTE","TR"].includes(kind);
        if (starts) { finish(); kind = tag; }
        if (tag === "UL" || tag === "OL") list.push({ordered:tag==="OL",i:0});
        if ((tag === "TD" || tag === "TH") && plain.trim()) push("  "," | ");
        const href = tag === "A" ? safeLink(e.getAttribute("href")) : "";
        if (href && links.length < 32 && !links.includes(href)) links.push(href);
        const mark = /^(STRONG|B)$/.test(tag) ? "**" : /^(EM|I)$/.test(tag) ? "*" : "";
        if (href) push("","["); else if (mark) push("",mark);
        for (const child of e.childNodes) walk(child, depth+1);
        if (href) push("","]("+href+")"); else if (mark) push("",mark);
        if (tag === "UL" || tag === "OL") list.pop();
        if (starts) { finish(); kind = before; }
      }
      try {
        for (const child of root.childNodes) walk(child,1);
        finish();
        return JSON.stringify({title:clean(metadata("#activity-name")||meta('meta[property="og:title"]')),
          account:clean(metadata("#js_name")), author:clean(metadata("#js_author_name")||meta('meta[name="author"]')),
          published:clean(metadata("#publish_time")||meta('meta[property="article:published_time"]')), blocks});
      } catch { return ""; }
    })()
    """#
}

#if canImport(SwiftUI) && canImport(WebKit)
import SwiftUI
import WebKit

@MainActor
struct OfficialArticleReader: View {
    let article: OfficialArticle
    @Environment(\.dismiss) private var dismiss
    @State private var large = false
    @State private var copied = false
    @State private var selectedImage: URL?

    var body: some View {
        NavigationStack {
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 16) {
                    Text(verbatim: article.title).font(.title.bold()).accessibilityAddTraits(.isHeader)
                    Text(verbatim: [article.account, article.author, article.published]
                        .filter { !$0.isEmpty }.joined(separator: " · "))
                        .font(.subheadline).foregroundStyle(.secondary)
                    Divider()
                    ForEach(article.blocks.indices, id: \.self) { i in
                        let block = article.blocks[i]
                        if block.kind.hasPrefix("H") {
                            Text(verbatim: block.text).font(.title3.bold()).accessibilityAddTraits(.isHeader)
                        } else if block.kind == "PRE" || block.kind == "TR" {
                            Text(verbatim: block.text).font(.system(.callout, design: .monospaced))
                                .padding(12).frame(maxWidth: .infinity, alignment: .leading)
                                .background(.quaternary, in: RoundedRectangle(cornerRadius: 10))
                        } else {
                            Text(verbatim: (block.kind == "LI" ? "•  " : "") + block.text)
                                .font(large ? .title3 : .body).lineSpacing(7)
                                .padding(.leading, block.kind == "BLOCKQUOTE" ? 14 : 0)
                                .overlay(alignment: .leading) {
                                    if block.kind == "BLOCKQUOTE" { Capsule().fill(.tint).frame(width: 3) }
                                }
                        }
                        ForEach(Array((block.images ?? []).enumerated()), id: \.offset) { index, url in
                            Button { selectedImage = url } label: {
                                Label("查看配图 \(index + 1)", systemImage: "photo")
                            }.font(.subheadline)
                        }
                        ForEach(block.links ?? [], id: \.self) { link in
                            ShareLink(item: link) {
                                Label(link.host ?? "链接", systemImage: "link")
                                    .font(.subheadline).lineLimit(1)
                            }
                        }
                    }
                }.frame(maxWidth: 680, alignment: .leading).padding(22).textSelection(.enabled)
            }
            .navigationTitle("阅读模式")
            .sheet(isPresented: Binding(get: { selectedImage != nil }, set: { if !$0 { selectedImage = nil } })) {
                if let selectedImage { WeChatImagePreview(urls: [selectedImage], initial: selectedImage) }
            }
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            #endif
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("原网页") { dismiss() } }
                ToolbarItem(placement: .primaryAction) {
                    HStack {
                        Button { large.toggle() } label: { Image(systemName: "textformat.size") }
                            .accessibilityLabel(large ? "标准字号" : "放大字号")
                        Button {
                            #if os(iOS)
                            UIPasteboard.general.setItems([["public.utf8-plain-text": article.markdown]],
                                                         options: [.localOnly: true, .expirationDate: Date().addingTimeInterval(300)])
                            #elseif os(macOS)
                            NSPasteboard.general.clearContents()
                            NSPasteboard.general.setString(article.markdown, forType: .string)
                            #endif
                            copied = true
                        } label: { Label(copied ? "已复制" : "复制 Markdown", systemImage: copied ? "checkmark" : "doc.on.doc") }
                    }
                }
            }
        }
    }
}
#endif
