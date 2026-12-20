#if canImport(SwiftUI) && canImport(WebKit)
import Foundation
import WebKit
#if os(iOS)
import UIKit
#endif

/// A game may request placement of a labelled system button. It cannot
/// invoke a tap, replace the label with a transparent image or request a
/// credential. The existing native confirmation and scope checks still run.
@MainActor
enum MiniGameUserButton {
    struct Placement {
        let frame: CGRect
        let language: String
        init?(_ p: [String: Any], bounds: CGRect) {
            guard let box = p["style"] as? [String: Any],
                ["left", "top", "width", "height"].allSatisfy({ key in
                    guard let number = box[key] as? NSNumber else { return false }
                    return CFGetTypeID(number) != CFBooleanGetTypeID()
                }),
                let x = box["left"] as? Double, let y = box["top"] as? Double,
                let w = box["width"] as? Double, let h = box["height"] as? Double,
                [x, y, w, h].allSatisfy(\.isFinite), w > 0, h > 0, w <= 8192, h <= 8192,
                bounds.width >= 120, bounds.height >= 56,
                ["text", "image"].contains(p["type"] as? String ?? ""),
                p["withCredentials"] == nil || p["withCredentials"] as? Bool == false,
                let language = p["lang"] as? String, ["zh_CN", "zh_TW", "en"].contains(language)
            else { return nil }
            let requested = CGRect(x: x, y: y, width: w, height: h)
            guard requested.intersects(bounds) else { return nil }
            let width = min(max(116, w), min(236, bounds.width - 4))
            let height = min(max(40, h), 56)
            frame = CGRect(
                x: min(max(bounds.minX, requested.midX - width / 2), bounds.maxX - width),
                y: min(max(bounds.minY, requested.midY - height / 2), bounds.maxY - height), width: width,
                height: height)
            self.language = language
        }
    }

    static func result(_ raw: String) -> [String: Any] {
        guard let payload = MiniProgramHostPermissions.object(raw),
            payload["errMsg"] as? String == "getUserProfile:ok", let profile = payload["userInfo"] as? [String: Any],
            let nickname = profile["nickName"] as? String, !nickname.isEmpty, nickname.utf8.count <= 1024
        else { return ["errMsg": "getUserInfo:fail denied or unavailable"] }
        var publicInfo = ["nickName": nickname]
        if let avatar = profile["avatarUrl"] as? String, avatar.utf8.count <= 2048,
            let url = URLComponents(string: avatar), url.scheme == "https", url.host?.isEmpty == false,
            url.password == nil, url.user == nil
        {
            publicInfo["avatarUrl"] = avatar
        }
        return ["errMsg": "getUserInfo:ok", "userInfo": publicInfo]
    }

    #if os(iOS)
    @MainActor final class Presenter {
        private var items = [Int: UIButton]()
        private var pending = Set<Int>()
        private weak var owner: WKWebView?
        private var generation = 0
        private var suspended = false

        func suspend(_ value: Bool) {
            suspended = value
            if value { generation += 1 }
            for item in items.values { item.isEnabled = !value }
        }
        func clear() {
            generation += 1
            for item in items.values { item.removeFromSuperview() }
            items.removeAll()
            owner = nil
        }
        func apply(
            _ p: [String: Any], view: WKWebView,
            request: @escaping @MainActor (String) async -> String?,
            deliver: @escaping @MainActor ([String: Any]) -> Void
        ) -> Bool {
            guard !suspended, let id = p["id"] as? Int, (1...2_147_483_647).contains(id),
                let action = p["action"] as? String, owner == nil || owner === view
            else { return false }
            if let button = items[id] {
                switch action {
                case "show": button.isHidden = false
                case "hide":
                    button.isHidden = true
                    generation += 1
                case "destroy":
                    button.removeFromSuperview()
                    items.removeValue(forKey: id)
                default: return false
                }
                return true
            }
            guard action == "create", items.count < 3, let place = Placement(p, bounds: view.bounds) else {
                return false
            }
            owner = view
            let button = UIButton(type: .system)
            button.frame = place.frame
            button.backgroundColor = .systemBlue
            button.setTitleColor(.white, for: .normal)
            button.setTitle("授权头像昵称", for: .normal)
            button.accessibilityLabel = "授权小游戏使用头像和昵称"
            button.layer.cornerRadius = 8
            button.addAction(
                UIAction { [weak self, weak button] _ in
                    Task { @MainActor [weak self, weak button] in
                        guard let self, let button, button.window != nil, self.items[id] === button,
                            !button.isHidden, !self.suspended, self.pending.insert(id).inserted
                        else { return }
                        defer { self.pending.remove(id) }
                        let revision = self.generation
                        guard let raw = await request(place.language), revision == self.generation,
                            self.items[id] === button, button.window != nil, !button.isHidden, !self.suspended
                        else { return }
                        var body = MiniGameUserButton.result(raw)
                        body["id"] = id
                        deliver(body)
                    }
                }, for: .touchUpInside)
            items[id] = button
            view.addSubview(button)
            return true
        }
    }
    #endif

    static let source = #"""
        const userButtons=new Map();
        function buttonTap(value){
          const set=userButtons.get(value?.id);
          if(set&&!hidden&&!stopped)send(set,{errMsg:value.errMsg,userInfo:value.userInfo})
        }
        if(features.has("ltGameProfileButton"))wx.createUserInfoButton=(o={})=>{
          if(hidden||stopped||o.withCredentials||userButtons.size>=3||!o.style)unavailable(-6);
          const id=++counter,set=new Set(),style=o.style;
          userButtons.set(id,set);
          const command=(action,extra={})=>invoke("ltGameProfileButton",{id,action,...extra},r=>{
            if(r?.errMsg!=="ltGameProfileButton:ok"&&userButtons.has(id)){
              send(set,{errMsg:"getUserInfo:fail button unavailable"});
              if(action==="create")userButtons.delete(id)
            }
          });
          command("create",{type:o.type,lang:o.lang||"zh_CN",style:{left:style.left,top:style.top,
            width:style.width,height:style.height}});
          return {onTap:fn=>add(set,fn),offTap:fn=>remove(set,fn),
            show(){if(userButtons.has(id))command("show")},
            hide(){if(userButtons.has(id))command("hide")},
            destroy(){if(userButtons.delete(id)){set.clear();command("destroy")}}}
        };
        """#
}
#endif
