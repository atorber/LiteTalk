import Foundation
import WebKit

/// Only use assets from the requested package. A page can prefer Skyline
/// without providing native render bytecode that this host could interpret.
struct MiniProgramWebRenderer {
    let skyline: Bool
    let route: String
    let packageRoot: String
    let block: Bool
    let contentBox: Bool
    let disableScroll: Bool
    private let downloadOrigins: [String]

    init(
        route: String, root: String, requested: String?, config: [String: Any],
        policy: MiniProgramNetworkPolicy? = nil
    ) {
        downloadOrigins = policy?.pageDownloadOrigins ?? []
        self.route = route
        packageRoot = root.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        let global = config["global"] as? [String: Any] ?? [:]
        let pages = config["page"] as? [String: Any] ?? [:]
        let page = (pages[route + ".html"] ?? pages[route]) as? [String: Any] ?? [:]
        let layers = [config["window"], global["window"], global, config, page["window"], page]
            .compactMap { $0 as? [String: Any] }
        var renderer: String?
        var options: [String: Any] = [:]
        var disabled = false
        for layer in layers {
            let raw = layer["renderer"]
            renderer = raw as? String ?? (raw as? [String: Any])?["default"] as? String ?? renderer
            disabled = layer["disableScroll"] as? Bool ?? disabled
            if let group = layer["rendererOptions"] as? [String: Any], let opts = group["skyline"] as? [String: Any] {
                options.merge(opts) { _, new in new }
            }
        }
        skyline = (requested ?? renderer) == "skyline"
        block = options["defaultDisplayBlock"] as? Bool ?? false
        contentBox = options["defaultContentBox"] as? Bool ?? false
        disableScroll = disabled
    }

    var valid: Bool {
        func safe(_ name: String) -> Bool {
            !name.isEmpty && name.utf8.count <= 1024 && !name.hasPrefix("/") && !name.contains("\\")
                && !name.contains(":") && !name.contains("%") && !name.contains("#") && !name.contains("?")
                && !name.utf8.contains(0)
                && !name.split(separator: "/", omittingEmptySubsequences: false).contains {
                    $0.isEmpty || $0 == "." || $0 == ".."
                }
        }
        return safe(route) && (packageRoot.isEmpty || (safe(packageRoot) && route.hasPrefix(packageRoot + "/")))
    }

    var keys: [String] {
        var names = [route]
        if !packageRoot.isEmpty, route.hasPrefix(packageRoot + "/") {
            names.append(String(route.dropFirst(packageRoot.count + 1)))
        }
        return names.flatMap { [$0, "./" + $0, "/" + $0] }
    }

    var baseStyle: String {
        guard skyline else { return "" }
        let display = block ? "block" : "flex"
        let box = contentBox ? "content-box" : "border-box"
        return """
            html, body, wx-page, wx-page-body { min-height:100%; }
            wx-view, wx-cover-view, wx-list-view, wx-grid-view {
              display:\(display); flex-direction:column; min-width:0; min-height:0;
            }
            wx-view, wx-scroll-view, wx-list-view, wx-grid-view, wx-image, wx-text, wx-cover-view {
              box-sizing:\(box);
            }
            wx-list-view, wx-grid-view { overflow-y:auto; -webkit-overflow-scrolling:touch; }
            wx-grid-view { display:grid; }
            wx-scroll-view { min-height:0; min-width:0; }
            wx-sticky-header { position:sticky; top:0; z-index:1; }
            wx-span { display:inline; }
            \(disableScroll ? "html,body { overflow:hidden; height:100%; }" : "")
            """
    }

    @MainActor func prepare(in view: WKWebView) async throws {
        _ = try await view.callAsyncJavaScript(
            """
            if(css) {
              const style=document.createElement('style');
              style.dataset.ltSkyline='fallback';
              style.textContent=css;
              document.head.appendChild(style)
            }
            """, arguments: ["css": baseStyle], in: nil, contentWorld: .page)
    }

    /// Register a real generate function, never a synthetic success document.
    /// Older packs register only a map entry; newer ones signal readiness
    /// themselves. Respect the latter, including delayed glass-easel setup.
    @MainActor func activate(in view: WKWebView, template: [[String: Any]]? = nil, style: String = "",
                             units: [String: Any] = [:]) async throws
        -> Bool
    {
        let params: [String: Any] = [
            "roots": keys, "raw": template ?? [], "wxss": style, "units": units,
            "downloads": template == nil ? [] : downloadOrigins,
            "packageVideo": MiniProgramPageMedia.packageVideoPrefix, "packageRoot": packageRoot,
        ]
        return try await view.callAsyncJavaScript(Self.activation, arguments: params, in: nil, contentWorld: .page)
            as? Bool == true
    }

    private static let activation = #"""
        if(typeof window.__generateFunc__==="function")return true;
        const code=window.__wxAppCode__;
        if(!code)return false;
        const key=roots[0]+".wxml",own=(o,k)=>o!=null&&Object.prototype.hasOwnProperty.call(o,k);
        for (const suffix of [".wxml",".wxss"]){
          const target=roots[0]+suffix;
          if(code[target]!==undefined)continue;
          const source=roots.find(n=>own(code,n+suffix));
          if(source)code[target]=code[source+suffix]
        }
        let generate=code[key];
        if(Array.isArray(generate)&&generate[0])generate=generate[0][generate[1]];
        if(!generate&&typeof window.$gwx==="function"){
          const known=window.__WXML_GLOBAL__?.entrys;
          const source=roots.find(n=>own(known,n+".wxml"));
          if(source)generate=window.$gwx(source+".wxml")
        }
        // Interpret a bounded, prevalidated WXML tree, not arbitrary expressions.
        // It still renders via WAWebview and the ordinary page-data/event bridge.
        if(!generate&&raw.length){
          const unwrap=x=>own(x,"__wxspec__")&&own(x,"__value__")?x.__value__:x;
          const blocked=k=>typeof k!=="number"&&(typeof k!=="string"||
              ["__proto__","prototype","constructor","globalThis","window","document","Function","eval","WeixinJSBridge"].includes(k));
          const pick=(o,k)=>!blocked(k)&&own(o,k)?unwrap(o[k]):undefined;
          const scalar=v=>v!=null&&(typeof v==="object"||typeof v==="function")?"":v;
          const print=v=>String(scalar(v)??"");
          const rpx=s=>s.replace(/(-?(?:\d*\.)?\d+)rpx\b/gi,(_,number)=>(Number(number)/7.5)+"vw");
          generate=env=>{
            let remaining=10000,chars=1048576,steps=140000;
            const check=s=>{
              if(typeof s==="string"&&(s.length>262144||(chars-=s.length)<0))throw new Error("page text too large");
              return s
            };
            function evaluate(t,scope,unit,h=0){
              if(--steps<0||h>72)throw new Error("expression too large");
              const [op,x,y,z]=t;
              const run=k=>evaluate(k,scope,unit,h+1);
              switch(op){
                case "k": return x;
                case "undefined": return;
                case "get":
                  for(let s=scope;s;s=s.outer)if(own(s.data,x))return pick(s.data,x);
                  return;
                case "at": return pick(run(x),run(y));
                case "concat": return check(x.map(part=>check(print(run(part)))).join(""));
                case "unary":{
                  const v=run(y);
                  return x==="!"?!v:x==="typeof"?typeof v:x==="-"?-scalar(v):+scalar(v)
                }
                case "?":return run(x)?run(y):run(z);
                case "&&":return run(x)&&run(y);
                case "||":return run(x)||run(y);
                case "??":return run(x)??run(y);
                case "array":{
                  const a=[];
                  for(const [spread,item] of x){
                    const v=run(item);
                    if(!spread)a.push(v);
                    else if(Array.isArray(v)&&v.length+a.length<=2000){
                      steps-=v.length;
                      for(let i=0;i<v.length;i++)a.push(pick(v,i))
                    }else throw new Error("invalid spread")
                  }
                  return a
                }
                case "object":{
                  const obj=Object.create(null);
                  for(const [k,item] of x){
                    const v=run(item);
                    if(k!==null){if(!blocked(k))obj[k]=v}
                    else if(v!=null&&typeof v==="object"){
                      const keys=Object.keys(v);
                      if(keys.length>2000||(steps-=keys.length)<0)throw new Error("invalid spread");
                      for(const p of keys)if(!blocked(p))obj[p]=pick(v,p)
                    }
                  }
                  return obj
                }
                case "constant":return evaluate(unit.modules[x][y],null,unit,h+1);
                case "call":{
                  const [,params,body]=unit.modules[x][y],data=Object.create(null);
                  params.forEach((p,i)=>data[p]=i<z.length?run(z[i]):undefined);
                  return evaluate(body,{data},unit,h+1)
                }
              }
              const l=run(x),r=run(y);
              if(op==="===")return l===r;
              if(op==="!==")return l!==r;
              if(op==="==")return l===r||(scalar(l)===l&&scalar(r)===r&&l==r);
              if(op==="!=")return !(l===r||(scalar(l)===l&&scalar(r)===r&&l==r));
              const a=scalar(l),b=scalar(r);
              switch(op){
                case "+":return check(a+b);
                case "-":return a-b;
                case "*":return a*b;
                case "/":return a/b;
                case "%":return a%b;
                case ">":return a>b;
                case "<":return a<b;
                case ">=":return a>=b;
                case "<=":return a<=b;
                default:throw new Error("unknown binding")
              }
            }
            function render(nodes,scope,unit,slots=null,depth=0){
              if(depth>48)throw new Error("template nesting");
              const output=[];
              let matched=false;
              for(const n of nodes){
                if(--remaining<0)throw new Error("template too large");
                if(own(n,"text")){
                  matched=false;
                  output.push(check(n.expr?print(evaluate(n.expr,scope,unit)):n.text));
                  continue
                }
                const a=n.attr,get=(k,s)=>own(n.expr,k)?evaluate(n.expr[k],s,unit):a[k];
                const alternate=own(a,"wx:else")||own(a,"wx:elif");
                if(alternate&&matched)continue;
                if(!alternate)matched=false;
                const repeated=own(a,"wx:for"),list=repeated?get("wx:for",scope):null;
                if(repeated&&(!list||!["object","string"].includes(typeof list)))continue;
                const keys=list&&typeof list==="object"&&!Array.isArray(list)?Object.keys(list):null;
                const count=keys?keys.length:list?list.length:1;
                if(count>2000)throw new Error("too many rows");
                for(let i=0;i<count;i++){
                  if(--remaining<0)throw new Error("template too large");
                  const index=keys?keys[i]:i;
                  if(blocked(index))continue;
                  const row=list?{data:{[a["wx:for-item"]||"item"]:pick(list,index),[a["wx:for-index"]||"index"]:index},outer:scope}:scope;
                  const condition=own(a,"wx:if")?"wx:if":own(a,"wx:elif")?"wx:elif":null;
                  if(condition&&!get(condition,row))continue;
                  if(condition)matched=true;
                  if(n.tag==="include"){
                    const ref=units[n.ref];
                    output.push(...render(ref.nodes,row,ref,slots,depth+1));
                    continue
                  }
                  if(n.tag==="template"){
                    const id=print(get("is",row));
                    const ref=[unit,...unit.imports.map(p=>units[p])].find(u=>own(u.templates,id));
                    if(ref&&!blocked(id)){
                      const data=get("data",row);
                      output.push(...render(ref.templates[id],{data:data&&typeof data==="object"?data:{}},ref,slots,depth+1))
                    }
                    continue
                  }
                  if(n.tag==="slot"){
                    const id=print(get("name",row)),items=slots?.nodes.filter(c=>(c.attr?.slot||"")===id);
                    const body=items?.length?render(items,slots.scope,slots.unit,slots.outer,depth+1):render(n.children,row,unit,slots,depth+1);
                    output.push(...body);
                    continue
                  }
                  if(n.tag==="block"){output.push(...render(n.children,row,unit,slots,depth+1));continue}
                  const attr={};
                  for(const k of Object.keys(a)){
                    if(k.startsWith("wx:")||k==="slot")continue;
                    const data=check(get(k,row));
                    if(k==="style"){
                      const css=print(data);
                      if(!css.includes("\\")&&!/(url|expression|image-set|image)\s*\(|@import|\/\*|[{}]/i.test(css))attr.style=rpx(css)
                    }else if(k==="src"){
                      const url=print(data);
                      if(url.length>8192||url.includes("\\")||url.trim()!==url||/[\u0000-\u001f]/.test(url))continue;
                      if((!url.includes(":")&&!url.startsWith("//"))||url.startsWith("wxfile://"))attr.src=url;
                      else if(/^https:\/\//i.test(url)){
                        try{
                          const remote=new URL(url);
                          if(!remote.username&&!remote.password&&downloads.includes(remote.origin))attr.src=remote.href
                        }catch(_){}
                      }
                    }else attr[k]=data
                  }
                  if(n.ref){
                    const ref=units[n.ref],props=Object.create(null),host={};
                    for(const k of Object.keys(attr)){
                      if(/^(id|class|style|hidden|data-|aria-|bind|catch)/.test(k))host[k]=attr[k];
                      props[k]=attr[k]
                    }
                    host.class=((host.class||"")+" "+ref.cssClass).trim();
                    const content={nodes:n.children,scope:row,unit,outer:slots};
                    output.push({tag:"wx-view",attr:host,children:render(ref.nodes,{data:props},ref,content,depth+1)});
                    continue
                  }
                  const children=render(n.children,row,unit,slots,depth+1);
                  // WAWebview requests microphone permission according to muted
                  // before it looks at enableMic. A disabled mic stays disabled.
                  if(n.tag==="live-pusher"&&attr.enableMic===false)attr.muted=true;
                  if(n.tag==="video"&&window.__wxConfig?.platform==="ios"&&attr.src&&!attr.src.includes(":")){
                    const parts=attr.src.startsWith("/")?[]:roots[0].split("/").slice(0,-1);
                    let valid=true;
                    for(const name of attr.src.split("/")){
                      if(!name||name===".")continue;
                      if(name===".."){ if(!parts.pop()){valid=false;break} }
                      else parts.push(name)
                    }
                    const path=parts.join("/");
                    if(valid&&path&&!path.startsWith("__")&&!/[%?#]/.test(path)&&path.length<=1024&&
                       (!packageRoot||path.startsWith(packageRoot+"/")))attr.src=packageVideo+path;
                    else delete attr.src
                  }
                  output.push({tag:"wx-"+n.tag,attr,children})
                }
              }
              return output
            }
            return {tag:"wx-page",attr:{},children:render(raw,{data:env},units["/"+key]||{})}
          };
          function attachStyle(text,scope){
            if(!text||scope&&text.includes("@"))return;
            const sheet=document.createElement("style");
            sheet.dataset.ltTemplate=scope||roots[0];
            sheet.textContent=rpx(text).replace(/(^|[},])([^{}]+)\{/g,(_,pre,list)=>
              pre+list.split(",").map(selector=>{
                const rule=selector.trim().replace(/(^|[\s>+~])(page|view|text|button|scroll-view|image|navigator|swiper|input|textarea|list-view|grid-view|map|canvas|video)(?=$|[.#:\s>+~\[])/g,
                  (_,start,tag)=>start+(tag==="page"?"body":"wx-"+tag));
                if(!scope)return rule;
                return rule.startsWith(":host")?scope+rule.slice(5):scope+" "+rule
              }).join(",")+"{");
            document.head.appendChild(sheet)
          }
          attachStyle(wxss,"");
          for(const u of Object.values(units))if(u.style)attachStyle(u.style,"."+u.cssClass);
        }
        if(typeof generate!=="function")return false;
        code[key]=generate;
        if(typeof window.__wxAppCodeReadyCallback__==="function")window.__wxAppCodeReadyCallback__(generate);
        else document.dispatchEvent(new CustomEvent("generateFuncReady",{detail:{generateFunc:generate}}));
        return true;
        """#
}

/// Safe subset for packages that supply WXML source but not a compiled view.
/// Only explicitly resolved package tags; no native action injection or DTDs.
final class MiniProgramWXMLParser: NSObject, XMLParserDelegate {
    private let extras: Set<String>

    init(components: Set<String> = [], package: Bool = false) {
        extras = package ? components.union(["wxs","template","import","include","slot"]) : []
    }
    private final class Node {
        let tag: String
        let attributes: [String: String]
        var children: [[String: Any]] = []
        init(_ tag: String, _ attrs: [String: String]) {
            self.tag = tag
            attributes = attrs
        }
    }
    private var stack: [Node] = []
    private var nodes = 0
    private var result: [[String: Any]]?
    static let tags: Set<String> = [
        "view", "block", "text", "image", "button", "scroll-view", "swiper", "swiper-item", "progress",
        "navigator", "icon", "input", "textarea", "switch", "checkbox", "checkbox-group", "radio", "radio-group",
        "label", "form", "slider", "rich-text", "movable-area", "movable-view", "cover-view", "cover-image",
        "canvas", "video", "live-player", "live-pusher", "camera", "picker", "picker-view", "picker-view-column",
        "map", "page-container", "page-meta", "root-portal", "match-media", "navigation-bar",
        "list-view", "grid-view", "sticky-section", "sticky-header", "span",
    ]
    private static let directives: Set<String> = [
        "wx:for", "wx:for-index", "wx:for-item", "wx:if", "wx:elif", "wx:else", "wx:key",
    ]
    /// WXML allows bare boolean attributes, including wx:else. Only expand
    /// attribute tokens inside a tag, never matching quoted text or comments.
    private static func xml(_ source: String) -> String? {
        let bare: Set<String> = [
            "wx:else", "scroll-y", "scroll-x", "disabled", "checked", "selectable", "autofocus",
            "auto-height", "password", "focus", "hidden", "plain", "loading", "vertical", "circular", "muted", "loop",
            "controls", "autoplay", "enable-flex", "show-scrollbar", "show-location", "enable-scroll",
            "enable-zoom", "enable-rotate", "show-compass", "enable-mic", "enable-camera", "autopush",
        ]
        let bytes = Array(source.utf8)
        var out = [UInt8]()
        var tag = false
        var quote: UInt8 = 0
        var i = 0
        func space(_ c: UInt8) -> Bool { c == 9 || c == 10 || c == 13 || c == 32 }
        while i < bytes.count {
            let c = bytes[i]
            // XML's tokenizer must not interpret WXML comparisons/logical
            // operators or inline pure module bodies as tags or entities.
            if !tag && bytes[i...].starts(with: "<wxs".utf8), i + 4 < bytes.count,
               space(bytes[i+4]), let close = bytes[i...].firstIndex(of: 62), close - i <= 1024 {
                out.append(contentsOf: bytes[i...close])
                i = close + 1
                if bytes[close-1] != 47 {
                    let start = i
                    while i < bytes.count && !bytes[i...].starts(with: "</wxs>".utf8) { i += 1 }
                    guard i < bytes.count, i - start <= 32_768 else { return nil }
                    let text = String(decoding: bytes[start..<i], as: UTF8.self)
                        .replacingOccurrences(of: "&", with: "&amp;").replacingOccurrences(of: "<", with: "&lt;")
                    out.append(contentsOf: text.utf8)
                }
                continue
            }
            if (!tag || quote != 0), c == 123, i + 1 < bytes.count, bytes[i+1] == 123 {
                guard let end = MiniProgramExpression.end(bytes, start: i) else { return nil }
                for k in i..<(end+2) {
                    let byte = bytes[k]
                    if byte == 38 && !["&amp;", "&lt;", "&gt;", "&quot;", "&apos;"].contains(where: {bytes[k...].starts(with: $0.utf8)}) {
                        out.append(contentsOf: "&amp;".utf8)
                    } else if byte == 60 { out.append(contentsOf: "&lt;".utf8) }
                    else if byte == quote && quote != 0 { out.append(contentsOf: (quote == 34 ? "&quot;" : "&apos;").utf8) }
                    else { out.append(byte) }
                }
                i = end + 2
                continue
            }
            if quote != 0 {
                if c == quote { quote = 0 }
            } else if !tag && c == 60 {
                if bytes[i...].starts(with: "<!--".utf8) {
                    i += 4
                    while i + 2 < bytes.count && !bytes[i...].starts(with: "-->".utf8) { i += 1 }
                    guard i + 2 < bytes.count else { return nil }
                    i += 3
                    continue
                }
                tag = true
            } else if tag {
                if c == 62 {
                    tag = false
                } else if c == 34 || c == 39 {
                    quote = c
                } else if i > 0, space(bytes[i - 1]), (97...122).contains(c) {
                    var end = i + 1
                    while end < bytes.count && !space(bytes[end]) && ![47, 61, 62].contains(bytes[end]) { end += 1 }
                    let name = String(decoding: bytes[i..<end], as: UTF8.self)
                    var next = end
                    while next < bytes.count && space(bytes[next]) { next += 1 }
                    if next < bytes.count, bytes[next] != 61, bare.contains(name) {
                        out.append(contentsOf: name.utf8)
                        out.append(contentsOf: (name == "wx:else" ? "=\"\"" : "=\"{{true}}\"").utf8)
                        i = end
                        continue
                    }
                }
            }
            out.append(c)
            i += 1
        }
        let xml = String(decoding: out, as: UTF8.self)
        return xml.contains("<!") || xml.contains("<?") ? nil : xml
    }

    func parse(_ source: String) -> [[String: Any]]? {
        guard !source.isEmpty, source.utf8.count <= 256 * 1024, let xml = Self.xml(source) else { return nil }
        let doc = "<mp-root xmlns:wx=\"urn:wx\" xmlns:bind=\"urn:bind\" xmlns:catch=\"urn:catch\">" + xml + "</mp-root>"
        let parser = XMLParser(data: Data(doc.utf8))
        parser.shouldResolveExternalEntities = false
        parser.externalEntityResolvingPolicy = .never
        parser.delegate = self
        guard parser.parse(), parser.parserError == nil, stack.isEmpty, let result, !result.isEmpty else { return nil }
        return result
    }
    func parser(
        _ parser: XMLParser, didStartElement tag: String, namespaceURI: String?,
        qualifiedName qName: String?, attributes attrs: [String: String]
    ) {
        nodes += 1
        guard nodes <= 3000, stack.count <= 36, attrs.count <= 64,
            stack.isEmpty ? tag == "mp-root" : (Self.tags.contains(tag) || extras.contains(tag)),
            !["wxs", "import"].contains(tag) || stack.count == 1
        else {
            parser.abortParsing()
            return
        }
        var normalized = [String: String]()
        for (raw, value) in attrs {
            if tag == "mp-root" && ["xmlns:wx", "xmlns:bind", "xmlns:catch"].contains(raw) { continue }
            var key = raw
            if raw.hasPrefix("bind:") || raw.hasPrefix("catch:") {
                guard raw.range(of: #"^(bind|catch):[a-zA-Z][a-zA-Z0-9_-]{0,63}$"#, options: .regularExpression) != nil
                else {
                    parser.abortParsing()
                    return
                }
                key = raw.replacingOccurrences(of: ":", with: "")
            } else if raw.contains("-"), !raw.hasPrefix("wx:"), !raw.hasPrefix("data-"), !raw.hasPrefix("aria-") {
                // Compiled WXML already uses native property names, while raw
                // attributes use hyphens (e.g. enable-camera, canvas-id).
                let parts = raw.split(separator: "-", omittingEmptySubsequences: false)
                guard raw.utf8.count <= 100, !parts.contains(where: \.isEmpty) else {
                    parser.abortParsing()
                    return
                }
                key = String(parts[0]) + parts.dropFirst().map { $0.prefix(1).uppercased() + $0.dropFirst() }.joined()
            }
            guard !key.lowercased().hasPrefix("on"),
                !["__proto__", "prototype", "constructor", "srcdoc", "opentype"].contains(key.lowercased()),
                !key.contains(":") || Self.directives.contains(key),
                key.utf8.count <= 100, normalized[key] == nil, value.utf8.count <= 16_384
            else {
                parser.abortParsing()
                return
            }
            if key == "wx:for-item" || key == "wx:for-index" {
                guard value.range(of: #"^[A-Za-z_$][A-Za-z0-9_$]{0,63}$"#, options: .regularExpression) != nil,
                    !["__proto__", "prototype", "constructor"].contains(value)
                else {
                    parser.abortParsing()
                    return
                }
            }
            normalized[key] = value
        }
        guard ["wx:if", "wx:elif", "wx:else"].filter({ normalized[$0] != nil }).count <= 1 else {
            parser.abortParsing()
            return
        }
        stack.append(Node(tag, normalized))
    }
    func parser(_ parser: XMLParser, foundCharacters value: String) {
        guard let node = stack.last, !value.isEmpty else { return }
        if let prior = node.children.last?["text"] as? String {
            node.children[node.children.count - 1] = ["text": prior + value]
        } else {
            node.children.append(["text": value])
        }
    }
    func parser(_ parser: XMLParser, didEndElement tag: String, namespaceURI: String?, qualifiedName qName: String?) {
        guard let node = stack.popLast(), node.tag == tag else {
            parser.abortParsing()
            return
        }
        node.children.removeAll {
            ($0["text"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty == true
        }
        guard node.children.allSatisfy({ ($0["text"] as? String)?.utf8.count ?? 0 <= (tag == "wxs" ? 32_768 : 16_384) }) else {
            parser.abortParsing()
            return
        }
        var conditional = false
        for child in node.children {
            let attrs = child["attr"] as? [String: String] ?? [:]
            if attrs["wx:elif"] != nil || attrs["wx:else"] != nil {
                guard conditional, attrs["wx:for"] == nil else {
                    parser.abortParsing()
                    return
                }
            }
            conditional = attrs["wx:for"] == nil && (attrs["wx:if"] != nil || attrs["wx:elif"] != nil)
        }
        if let parent = stack.last {
            parent.children.append(["tag": tag, "attr": node.attributes, "children": node.children])
        } else {
            result = node.children
        }
    }
}

extension MiniProgramWebRenderer {
    static func parse(_ source: String) -> [[String: Any]]? {
        guard let raw = MiniProgramWXMLParser().parse(source) else { return nil }
        return try? MiniProgramExpression.compile(raw)
    }
    static func safeStyle(_ source: String) -> String {
        guard source.utf8.count <= 256 * 1024, !source.contains("\\"),
            source.range(of: #"(?i)(?:url|image-set|image|expression)\s*\(|@import|/\*"#, options: .regularExpression) == nil
        else { return "" }
        return source
    }
}
