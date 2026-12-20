import Foundation

#if canImport(WebKit) && canImport(SwiftUI)
import WebKit

/// On iOS the separated SDK leaves a placeholder while the host owns editing.
/// Keep real WebKit controls in the page's own DOM: keyboard, selection, IME and
/// paste stay in this WebView. Do not mirror keystrokes into native storage/logs.
@MainActor
enum MiniProgramPageText {
    static let methods: Set<String> = [
        "insertTextArea", "updateTextArea", "removeTextArea", "insertInput", "updateInput", "removeInput",
        "showKeyboard", "hideKeyboard", "setKeyboardValue", "getSelectedTextRange",
    ]

    static func perform(_ event: String, page: MiniProgramPageViewInstance, params: [String: Any]) async -> [String:
        Any]?
    {
        guard methods.contains(event), params.count <= 96, JSONSerialization.isValidJSONObject(params),
            let payload = try? JSONSerialization.data(withJSONObject: params), payload.count <= 512 * 1024,
            !Task.isCancelled
        else { return nil }
        let result = try? await page.webView.callAsyncJavaScript(
            script, arguments: ["command": event, "p": params, "pageId": page.webviewId], in: nil, contentWorld: .page)
        guard let fields = result as? [String: Any] else { return nil }
        return fields
    }

    // Enqueue after invokeCallbackHandler: WAWebview stores the numeric inputId
    // returned by showKeyboard before it accepts onKeyboardShow/ValueChange.
    static func activate(_ id: Int, page: MiniProgramPageViewInstance) {
        page.evaluateJS("window.__ltEditor?.activate(\(id));void 0;")
    }

    static func keyboardFrame(_ json: String, page: MiniProgramPageViewInstance) {
        guard let payload = try? JSONSerialization.jsonObject(with: Data(json.utf8)) as? [String: Any],
            let height = payload["height"] as? Int, (0...8192).contains(height)
        else { return }
        let duration = min(60_000, max(0, payload["duration"] as? Int ?? 0))
        page.evaluateJS("window.__ltEditor?.keyboard(\(height),\(duration));void 0;")
    }

    static let script = #"""
        if(!document.body || !window.WeixinJSBridge)return null;
        if(!window.__ltEditor){
          const fields=new Map();
          let focused=null,keyboardHeight=0;
          const clamp=(n,a,b,d)=>typeof n==="number"&&Number.isFinite(n)?Math.min(b,Math.max(a,n)):d;
          const emit=(event,f,data={})=>{
            if(fields.get(f.id)===f)WeixinJSBridge.subscribeHandler(event,{inputId:f.id,viewId:f.id,...data},pageId)
          };
          const value=f=>({value:f.el.value,cursor:f.el.selectionStart??f.el.value.length});
          const drop=f=>{fields.delete(f.id);f.el.value="";f.el.remove();if(focused===f)focused=null};
          function metrics(f,notify){
            const el=f.el,old=el.style.height;
            if(f.multi)el.style.height="0px";
            const height=Math.max(f.line,el.scrollHeight);
            const count=Math.max(1,Math.round(height/f.line));
            el.style.height=f.multi&&f.auto?Math.min(8192,height)+"px":old;
            const changed=height!==f.height||count!==f.lines;
            f.height=height;f.lines=count;
            if(changed&&notify&&f.multi)emit("onTextAreaHeightChange",f,{lineCount:count,height});
            return {height,lineCount:count}
          }
          function show(f){
            if(f.pending||focused===f||document.activeElement!==f.el)return;
            focused=f;
            emit("onKeyboardShow",f,{height:keyboardHeight,duration:0})
          }
          function make(id,multi,temporary){
            const el=document.createElement(multi?"textarea":"input");
            const f={id,el,multi,temporary,pending:false,hold:false,auto:false,line:20};
            el.dataset.ltEditor=String(id);
            el.autocomplete="off";
            el.style.cssText="box-sizing:border-box;margin:0;padding:0;outline:0;border:0;background:transparent;resize:none;min-width:0;-webkit-appearance:none;";
            el.addEventListener("focus",()=>show(f));
            // A temporarily inactive WKWebView can drop the DOM blur event.
            // Finish the same field once, even when a handler opens a new one.
            f.finish=()=>{
              if(fields.get(id)!==f)return;
              if(focused===f){
                focused=null;
                emit("onKeyboardComplete",f,value(f))
              }
              if(f.temporary&&!f.pending&&fields.get(id)===f)drop(f)
            };
            el.addEventListener("blur",f.finish);
            f.dismiss=()=>{el.blur();if(focused===f)f.finish()};
            const change=e=>{
              if(focused!==f||e.isComposing)return;
              if(el.value.length>el.maxLength)el.value=el.value.slice(0,el.maxLength);
              if(f.last===el.value)return;
              f.last=el.value;
              emit("onKeyboardValueChange",f,{...value(f),keyCode:e.inputType==="deleteContentBackward"?8:0});
              if(f.multi)metrics(f,true)
            };
            el.addEventListener("input",change);
            el.addEventListener("compositionend",change);
            el.addEventListener("keydown",e=>{
              if(e.key!=="Enter"||e.isComposing||e.keyCode===229||focused!==f||f.multi&&f.returnKey)return;
              e.preventDefault();
              emit("onKeyboardConfirm",f,value(f));
              if(!f.hold)f.dismiss()
            });
            fields.set(id,f);document.body.appendChild(el);
            return f
          }
          const apply=(f,p)=>{
            const el=f.el,s=p.style||{},css=el.style;
            if(!f.multi&&("password" in p||"type" in p)){
              el.type=p.password||p.type==="password"?"password":"text";
              el.inputMode=({number:"numeric",digit:"decimal",tel:"tel",email:"email"})[p.type]||"text";
              el.autocomplete=el.type==="password"?"new-password":"off"
            }
            if("confirmHold" in p)f.hold=!!p.confirmHold;
            if("confirmType" in p){
              f.returnKey=p.confirmType==="return";
              el.enterKeyHint=["done","go","next","search","send"].includes(p.confirmType)?p.confirmType:"enter"
            }
            if("placeholder" in p)el.placeholder=String(p.placeholder||"").slice(0,4096);
            if("disabled" in p)el.disabled=!!p.disabled;
            if("hidden" in p||"hide" in p)el.hidden=!!(p.hidden||p.hide);
            if("maxLength" in p||el.maxLength<0)el.maxLength=p.maxLength===-1?131072:clamp(p.maxLength,0,131072,131072);
            if("autoSize" in p)f.auto=!!p.autoSize;
            if("value" in p||"defaultValue" in p){
              const text=String(p.value??p.defaultValue??"").slice(0,131072);
              if(el.value!==text)el.value=text;
              f.last=el.value
            }
            if("fixed" in p||!css.position)css.position=p.fixed?"fixed":"absolute";
            if("zIndex" in p||!css.zIndex)css.zIndex=String(clamp(p.zIndex,1,1000000,1));
            for(const k of ["width","height","left","top","minHeight","maxHeight"]){
              if(!(k in s))continue;
              const coord=k==="left"||k==="top";
              const n=coord?clamp(s[k],-100000,100000,0):clamp(s[k],0,8192,0);
              css[k]=k==="maxHeight"&&!n?"none":n+"px"
            }
            if("fontSize" in s||!css.fontSize){
              const size=clamp(s.fontSize,6,160,16);
              f.line=Math.ceil(size*1.2+clamp(s.lineSpace,0,200,0));
              css.fontSize=size+"px";css.lineHeight=f.line+"px"
            }
            if(["left","right","center","start","end"].includes(s.textAlign))css.textAlign=s.textAlign;
            if(["bold","normal"].includes(s.fontWeight))css.fontWeight=s.fontWeight;
            for(const k of ["color","backgroundColor"])if(/^#[0-9a-f]{6}([0-9a-f]{2})?$/i.test(s[k]))css[k]=s[k];
            if(el.hidden||el.disabled)el.blur()
          };
          function execute(command,p){
            const id=p.inputId??p.viewId;
            if(command==="hideKeyboard"){
              if(id!=null&&id!==focused?.id)return null;
              if(focused)focused.dismiss();
              else if(id==null)document.activeElement?.blur?.();
              return {}
            }
            if(command==="getSelectedTextRange"){
              if(!focused||id!=null&&id!==focused.id)return null;
              return {start:focused.el.selectionStart,end:focused.el.selectionEnd}
            }
            if(!Number.isSafeInteger(id)||id<0||id>2147483647||p.safePassword||
               ["safe-password","wxpay"].includes(p.type))return null;
            const insert=command.startsWith("insert"),request=command==="showKeyboard";
            let f=fields.get(id);
            if(command.startsWith("remove")){
              if(!f)return null;
              f.el.blur();drop(f);return {}
            }
            if(f&&insert||f&&command.endsWith("TextArea")&&!f.multi)return null;
            if(!f){
              if(!(insert||request)||fields.size>=64||!(p.style?.width>0)||
                 !(p.autoSize||p.style.height>0)||request&&(p.disabled||p.hidden||p.hide))return null;
              f=make(id,command==="insertTextArea"||request&&p.multiple===true,request)
            }
            const el=f.el;
            apply(f,p);
            const result={inputId:id,...(f.multi?metrics(f,!insert):{})};
            if(request){
              if(el.disabled||el.hidden)return null;
              f.pending=true;
              el.focus({preventScroll:p.adjustPosition===false});
              if(document.activeElement!==el){f.pending=false;if(f.temporary)drop(f);return null}
            }
            if(request||command==="setKeyboardValue"&&(p.cursor!=null||p.selectionStart!=null)){
              const len=el.value.length;
              const cursor=clamp(p.cursor,0,len,len);
              const start=p.selectionStart>=0?clamp(p.selectionStart,0,len,len):p.cursor===-1?len:cursor;
              el.setSelectionRange(start,clamp(p.selectionEnd,start,len,start))
            }
            return result
          }
          window.__ltEditor={
            execute,
            activate(id){const f=fields.get(id);if(f){f.pending=false;show(f)}},
            keyboard(height,duration){keyboardHeight=height;if(focused)emit("onKeyboardHeightChange",focused,{height,duration})},
            suspend(){for(const f of [...fields.values()]){f.pending=false;f.dismiss();if(f.temporary&&fields.get(f.id)===f)drop(f)}}
          }
        }
        return window.__ltEditor.execute(command,p);
        """#
}
#endif
