#if canImport(WebKit) && canImport(SwiftUI)
import Foundation

/// Games have no page service. Advertise just the operations the current
/// session can use, and recheck the same policy at the native entry point.
@MainActor
struct MiniGameInteractions {
    static let sharing: Set<String> = ["shareAppMessage", "showShareMenu", "hideShareMenu", "updateShareMenu"]
    static let gated: Set<String> = sharing.union([
        "chooseImage", "saveImageToPhotosAlbum", "navigateToMiniProgram", "requestSubscribeMessage",
        "ltGameProfileButton",
    ])

    private(set) var available = Set<String>()
    private var destinations = Set<String>()

    init(session: MiniProgramSessionHandle, configuration: [String: Any]) {
        let launch = session.launchInfo
        guard !launch.isBuiltInDemo, launch.localWxapkgBase64 == nil, launch.versionType == 0,
            !session.sessionId.isEmpty, session.sessionId != "offline_demo",
            launch.accountUsername?.isEmpty == false, session.metadata.appId == launch.appId,
            session.metadata.appVersion > 0, Self.identifier(launch.appId)
        else { return }
        available.insert("requestSubscribeMessage")
        if session.metadata.username.range(of: "^[a-zA-Z0-9_-]+@app$", options: .regularExpression) != nil {
            available.formUnion(Self.sharing)
        }
        if let ids = configuration["navigateToMiniProgramAppIdList"] as? [String], ids.count <= 256 {
            destinations = Set(ids.filter { Self.identifier($0) && $0 != launch.appId })
            if !destinations.isEmpty { available.insert("navigateToMiniProgram") }
        }
        #if os(iOS)
        available.formUnion(["chooseImage", "saveImageToPhotosAlbum", "ltGameProfileButton"])
        #endif
    }

    private static func identifier(_ value: String) -> Bool {
        value.utf8.count == 18 && value.range(of: "^wx[0-9a-f]{16}$", options: .regularExpression) != nil
    }

    func permits(_ method: String, _ fields: [String: Any]) -> Bool {
        guard available.contains(method) else { return false }
        switch method {
        case "navigateToMiniProgram":
            guard let target = fields["appId"] as? String, destinations.contains(target),
                (fields["envVersion"] as? String ?? "release") == "release",
                fields["versionType"] == nil, fields["shortLink"] == nil, fields["noConfirm"] == nil
            else { return false }
            return true
        case "shareAppMessage", "showShareMenu", "updateShareMenu", "hideShareMenu":
            return fields["withShareTicket"] as? Bool != true && fields["toCurrentGroup"] as? Bool != true
                && fields["recipient"] == nil && fields["shareTicket"] == nil
        case "ltGameProfileButton":
            return ["create", "show", "hide", "destroy"].contains(fields["action"] as? String ?? "")
        case "saveImageToPhotosAlbum":
            guard let path = fields["filePath"] as? String else { return false }
            return path.hasPrefix("wxfile://") && !path.contains("..") && path.utf8.count <= 1024
        default: return true
        }
    }

    /// Run the shared DOM editor synchronously in the originating touch. A
    /// round trip through Swift would lose WebKit's input activation gesture.
    static let source = #"""
        const features=new Set(info.features||[]);
        const hasCallbacks=o=>["success","fail","complete"].some(k=>typeof o?.[k]==="function");
        function failure(name,o,reason="unavailable"){
          const error={errMsg:name+":fail "+reason};
          if(hasCallbacks(o)){queueMicrotask(()=>complete(o,false,error));return}
          const p=Promise.reject(error);p.catch(()=>{});return p
        }
        function local(name,o,run){
          let value;
          try{
            if(hidden||stopped||!o||typeof o!=="object")throw 0;
            value=run();
            if(!value)throw 0
          }catch(_){return failure(name,o,"invalid or inactive")}
          if(hasCallbacks(o)){queueMicrotask(()=>success(name,o,value));return}
          return Promise.resolve({...value,errMsg:name+":ok"})
        }
        function edit(command,p,pageId=0){
          \#(MiniProgramPageText.script)
        }
        let keyboard=null;
        function placeKeyboard(){
          if(!keyboard)return;
          const element=keyboard.el,v=host.visualViewport;
          const width=Math.max(80,Math.floor(v?.width||host.innerWidth||info.window.windowWidth)-16);
          Object.assign(element.style,{width:width+"px",left:((v?.offsetLeft||0)+8)+"px",
            top:Math.max(0,(v?.offsetTop||0)+(v?.height||host.innerHeight||info.window.windowHeight)-keyboard.height-8)+"px",
            borderRadius:"8px",padding:"6px 10px",boxShadow:"0 1px 6px #0004",webkitUserSelect:"text"})
        }
        host.visualViewport?.addEventListener("resize",placeKeyboard);
        host.visualViewport?.addEventListener("scroll",placeKeyboard);
        function endKeyboard(){
          const active=keyboard;
          if(active)edit("hideKeyboard",{inputId:active.id});
          if(keyboard===active)keyboard=null
        }
        function keyboardEvent(event,v){
          if(!keyboard||v?.inputId!==keyboard.id||stopped)return;
          if(event==="onKeyboardShow"||event==="onKeyboardHeightChange"){
            placeKeyboard();fire("KeyboardHeightChange",{height:v.height||0});return
          }
          const kind=({onKeyboardValueChange:"KeyboardInput",onKeyboardConfirm:"KeyboardConfirm",
            onKeyboardComplete:"KeyboardComplete"})[event];
          if(!kind)return;
          if(kind==="KeyboardComplete")keyboard=null;
          if(!hidden||kind==="KeyboardComplete")fire(kind,{value:String(v.value??"")})
        }
        wx.showKeyboard=(o={})=>local("showKeyboard",o,()=>{
          const max=o.maxLength??140,multiple=!!o.multiple;
          if(!Number.isInteger(max)||max<1||max>131072||!["number","text"].includes(o.keyboardType??"text"))return null;
          endKeyboard();
          const height=multiple?100:46,id=++counter;
          const result=edit("showKeyboard",{inputId:id,multiple,maxLength:max,confirmHold:!!o.confirmHold,
            confirmType:multiple?"return":o.confirmType||"done",type:o.keyboardType||"text",fixed:true,
            defaultValue:String(o.defaultValue??"").slice(0,max),adjustPosition:false,zIndex:100000,
            style:{width:200,height,fontSize:17,backgroundColor:"#ffffff",color:"#111111"}});
          if(!result)return null;
          const el=doc.querySelector('[data-lt-editor="'+id+'"]');
          if(!el)return null;
          keyboard={id,height,el,max};placeKeyboard();host.__ltEditor.activate(id);return {}
        });
        wx.updateKeyboard=(o={})=>local("updateKeyboard",o,()=>{
          if(!keyboard||typeof o.value!=="string")return null;
          const value=o.value.slice(0,keyboard.max);
          return edit("setKeyboardValue",{inputId:keyboard.id,value,cursor:value.length})?{}:null
        });
        wx.hideKeyboard=(o={})=>local("hideKeyboard",o,()=>{endKeyboard();return {}});
        // Menu events select a single handler. They never select a recipient
        // or turn opening the review sheet into a successful delivery.
        let shareGeneration=0,preparingShare=false;
        function share(o={}){
          if(hidden||stopped||!features.has("shareAppMessage")||!o||typeof o!=="object"||
             o.toCurrentGroup||o.shareTicket||o.withShareTicket)return failure("shareAppMessage",o);
          if(o.query!=null&&typeof o.query!=="string")return failure("shareAppMessage",o,"invalid query");
          const path=o.path||"game.js";
          if(typeof path!=="string"||(o.query&&path.includes("?")))return failure("shareAppMessage",o,"invalid path");
          return request("shareAppMessage",o,{title:o.title,desc:o.desc,path:path+(o.query?"?"+o.query:"")})
        }
        async function menuShare(){
          if(preparingShare||hidden||stopped||!features.has("shareAppMessage"))return;
          const generation=++shareGeneration;
          const fn=Array.from(events.get("ShareAppMessage")).pop();
          preparingShare=true;
          try{
            const value=fn?await fn({from:"menu"}):{};
            if(generation===shareGeneration&&!hidden&&!stopped)share(value??{})
          }catch(e){report(e)}
          finally{if(generation===shareGeneration)preparingShare=false}
        }
        function suspendInteractions(){
          shareGeneration++;preparingShare=false;
          endKeyboard()
        }
        function closeInteractions(){
          suspendInteractions();
          host.visualViewport?.removeEventListener("resize",placeKeyboard);
          host.visualViewport?.removeEventListener("scroll",placeKeyboard)
        }
        for(const name of ["chooseImage","saveImageToPhotosAlbum","navigateToMiniProgram","requestSubscribeMessage",
            "showShareMenu","hideShareMenu","updateShareMenu"]){
          if(!features.has(name)){blocked.add(name);wx[name]=o=>failure(name,o);continue}
          wx[name]=(o={})=>{
            if(stopped||hidden)return failure(name,o);
            if(name.endsWith("ShareMenu")&&(o.withShareTicket||o.menus!=null&&
               (!Array.isArray(o.menus)||o.menus.some(menu=>menu!=="shareAppMessage"))))return failure(name,o);
            if(name==="navigateToMiniProgram")return request(name,o,{appId:o.appId,path:o.path,extraData:o.extraData,envVersion:o.envVersion});
            if(name==="requestSubscribeMessage")return request(name,o,{tmplIds:o.tmplIds});
            return request(name,o)
          }
        }
        wx.shareAppMessage=share;
        if(!features.has("shareAppMessage"))for(const k of ["shareAppMessage","onShareAppMessage","offShareAppMessage"])blocked.add(k);
        """#
}
#endif
