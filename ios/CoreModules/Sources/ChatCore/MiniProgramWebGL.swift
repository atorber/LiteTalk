import Foundation
import WebKit

/// One isolated renderer per JSCore context, created only on the first GL
/// operation. No navigation, app bridge, shared cookies or interpolation of
/// script text. WebKit owns validation, graphics resources and shader execution.
/// The service queue can wait for GL queries; the UI queue must never wait.
final class MiniProgramWebGL: @unchecked Sendable {
    private final class Reply: @unchecked Sendable {
        private let lock = NSLock()
        private let semaphore = DispatchSemaphore(value: 0)
        private var value: String?
        func finish(_ response: String?) {
            lock.withLock { value = response }
            semaphore.signal()
        }
        func wait() -> String? {
            guard semaphore.wait(timeout: .now() + 5) == .success else { return nil }
            return lock.withLock { value }
        }
    }

    private let id = UUID()
    private let lock = NSLock()
    private var closed = false
    private var live = Set<Int>()
    private var capabilities: [String: Bool] = [:]
    @MainActor private static var renderers: [UUID: WKWebView] = [:]

    deinit { shutdown() }

    func shutdown() {
        let needed = lock.withLock { () -> Bool in
            guard !closed else { return false }
            closed = true
            live.removeAll()
            return true
        }
        guard needed else { return }
        Task { @MainActor [id] in Self.renderers.removeValue(forKey: id)?.stopLoading() }
    }

    /// JS-owned bitmaps can be collected without explicit disposal.
    func release(_ handle: Int) {
        guard lock.withLock({ live.remove(handle) != nil }) else { return }
        Task { @MainActor [id] in
            guard let view = Self.renderers[id] else { return }
            _ = try? await view.callAsyncJavaScript(
                "return globalThis.mpRelease?.(key)",
                arguments: ["key": handle], in: nil, contentWorld: .defaultClient)
        }
    }

    func supports(_ type: String) -> Bool {
        if let hit = lock.withLock({ closed ? false : capabilities[type] }) { return hit }
        guard !Thread.isMainThread, let response = request(#"{"op":"probe"}"#),
            let result = try? JSONSerialization.jsonObject(with: Data(response.utf8)) as? [String: Bool]
        else { return false }
        lock.withLock { capabilities = result }
        return result[type] == true
    }

    /// Called from this service's serial queue only. Invalidating on timeout
    /// prevents later commands from observing an unknown or partial GL state.
    func request(_ json: String) -> String? {
        guard !Thread.isMainThread, json.utf8.count <= 48_000_000, lock.withLock({ !closed }) else { return nil }
        let reply = Reply()
        Task { @MainActor [weak self] in
            guard let self, self.lock.withLock({ !self.closed }) else {
                reply.finish(nil)
                return
            }
            let view: WKWebView
            if let current = Self.renderers[id] {
                view = current
            } else {
                let cfg = WKWebViewConfiguration()
                cfg.websiteDataStore = .nonPersistent()
                cfg.preferences.javaScriptCanOpenWindowsAutomatically = false
                view = WKWebView(frame: CGRect(x: 0, y: 0, width: 4, height: 4), configuration: cfg)
                Self.renderers[id] = view
            }
            do {
                let script =
                    json.hasPrefix(#"{"op":"batch""#)
                    ? Self.dispatch : Self.initialize + Self.dispatch
                let result = try await view.callAsyncJavaScript(
                    script, arguments: ["packet": json],
                    in: nil, contentWorld: .defaultClient)
                guard let text = result as? String, text.utf8.count <= 48_000_000 else {
                    reply.finish(nil)
                    return
                }
                reply.finish(text)
            } catch { reply.finish(nil) }
        }
        guard let result = reply.wait() else {
            shutdown()
            return nil
        }
        if json.hasPrefix(#"{"op":"create""#), !result.hasPrefix(#"{"error""#),
            let row = try? JSONSerialization.jsonObject(with: Data(json.utf8)) as? [String: Any],
            let key = row["id"] as? Int
        {
            lock.withLock { _ = live.insert(key) }
        }
        return result
    }

    private static let dispatch = "return globalThis.mpGL(packet)"
    private static let initialize = #"""
        if (!globalThis.mpGL) {
          const contexts=new Map();
          let probe;
          const types=Object.freeze({Uint8Array,Uint8ClampedArray,Int8Array,Uint16Array,Int16Array,
            Uint32Array,Int32Array,Float32Array,Float64Array});
          const validSize=(w,h)=>Number.isInteger(w)&&Number.isInteger(h)&&w>=0&&h>=0&&
            w<=4096&&h<=4096&&w*h<=8388608;
          const resources=()=>Array.from(contexts.values()).reduce((n,t)=>n+t.canvas.width*t.canvas.height,0);
          const encode=v=>{
            const b=new Uint8Array(v.buffer,v.byteOffset,v.byteLength), parts=[];
            if(b.length>33554432)throw new RangeError("oversized readback");
            for(let i=0;i<b.length;i+=8192)parts.push(String.fromCharCode(...b.subarray(i,i+8192)));
            return btoa(parts.join(""))
          };
          function spec(obj) {
            const methods=[],constants=Object.create(null);
            for(let p=obj;p&&p!==Object.prototype;p=Object.getPrototypeOf(p)){
              for(const name of Object.getOwnPropertyNames(p)){
                if(name==="constructor"||!/^[A-Za-z][A-Za-z0-9_]+$/.test(name))continue;
                const d=Object.getOwnPropertyDescriptor(p,name);
                if(typeof d.value==="function")methods.push(name);
                if(typeof d.value==="number")constants[name]=d.value
              }
            }
            return {methods,constants}
          }
          function unpack(state,v) {
            if(v==null||typeof v!=="object")return v;
            if(Array.isArray(v))return v;
            if(v.ref){
              if(!state.objects.has(v.ref))throw new TypeError("unknown GL object");
              return state.objects.get(v.ref)
            }
            if(v.bytes!==undefined&&Object.hasOwn(types,v.kind)){
              const raw=atob(v.bytes);
              if(raw.length>33554432)throw new RangeError("oversized upload");
              const a=new Uint8Array(raw.length);
              for(let i=0;i<a.length;i++)a[i]=raw.charCodeAt(i);
              if(v.image){
                if(!validSize(v.w,v.h)||v.w*v.h*4!==a.length)throw new TypeError("invalid pixels");
                return new ImageData(new Uint8ClampedArray(a.buffer),v.w,v.h)
              }
              return new types[v.kind](a.buffer)
            }
            throw new TypeError("unsupported GL value")
          }
          function pack(state,v) {
            if(v==null||typeof v!=="object")return v;
            if(ArrayBuffer.isView(v))return {kind:v.constructor.name,bytes:encode(v)};
            if(Array.isArray(v))return v.map(x=>pack(state,x));
            const k=v.constructor.name;
            if(k==="WebGLActiveInfo")return {name:v.name,type:v.type,size:v.size};
            if(k==="WebGLShaderPrecisionFormat")return {rangeMin:v.rangeMin,rangeMax:v.rangeMax,precision:v.precision};
            if(k==="Object")return v;
            if(!state.refs.has(v)){
              if(state.objects.size>=16384)throw new RangeError("too many GL objects");
              const i=++state.next;
              state.objects.set(i,v);state.refs.set(v,i)
            }
            return {ref:state.refs.get(v),className:k}
          }
          function install(m){
            if(!["webgl","webgl2"].includes(m.type)||!Number.isSafeInteger(m.id)||m.id<1||contexts.has(m.id)||
               contexts.size>=6||!validSize(m.w,m.h)||resources()+m.w*m.h>16777216)
              throw new RangeError("invalid GL surface");
            const canvas=document.createElement("canvas");
            canvas.width=m.w;canvas.height=m.h;
            // A query can span multiple WK tasks. Preserve pixels until the next
            // client frame; otherwise the compositor may clear between two calls.
            const gl=canvas.getContext(m.type,{...m.options,preserveDrawingBuffer:true});
            if(!gl)throw new Error("context unavailable");
            const desc=spec(gl);
            const s={canvas,gl,refs:new WeakMap(),objects:new Map(),next:0,extensions:new Map(),
                methods:new Set(desc.methods),lost:false,restored:false,manual:null,requested:false};
            contexts.set(m.id,s);
            canvas.addEventListener("webglcontextlost",e=>{
              if(contexts.get(m.id)!==s)return;
              e.preventDefault();s.lost=true;s.objects.clear();s.extensions.clear();s.refs=new WeakMap()
            });
            canvas.addEventListener("webglcontextrestored",()=>{
              if(contexts.get(m.id)!==s)return;
              s.lost=false;s.restored=true;s.manual=null;s.requested=false
            });
            return desc
          }
          function execute(s,command){
            const [ext,name,args]=command,gl=s.gl;
            if(name==="resize"&&!ext){
              const [w,h]=args;
              if(!validSize(w,h)||resources()-s.canvas.width*s.canvas.height+w*h>16777216)
                throw new RangeError("invalid GL size");
              s.canvas.width=w;s.canvas.height=h;return
            }
            const root=ext?s.extensions.get(ext):s;
            if(!root||!root.methods.has(name)||args.length>16)throw new TypeError("unsupported GL method");
            const target=ext?root.object:gl;
            const values=args.map(x=>unpack(s,x));
            if(name==="bufferData"&&typeof values[1]==="number"&&(!Number.isSafeInteger(values[1])||values[1]>33554432))
              throw new RangeError("GPU buffer too large");
            if(name==="shaderSource"&&String(values[1]).length>1048576)throw new RangeError("shader too large");
            if(name==="texImage2D"&&values.length>=9||name==="texStorage2D"){
              if(!validSize(values[3],values[4]))throw new RangeError("texture too large")
            }
            if((name==="texImage3D"||name==="texStorage3D")&&
               (!validSize(values[3],values[4])||!Number.isInteger(values[5])||values[5]<0||values[5]>2048||
                values[3]*values[4]*values[5]>8388608))throw new RangeError("texture too large");
            if(name==="renderbufferStorage"&&!validSize(values[2],values[3])||
               name==="renderbufferStorageMultisample"&&(!validSize(values[3],values[4])||values[1]>8))
                throw new RangeError("renderbuffer too large");
            if(name==="getExtension"){
              const e=String(values[0]).toLowerCase();
              const obj=gl.getExtension(e);
              if(!obj)return null;
              const desc=spec(obj);
              s.extensions.set(e,{object:obj,methods:new Set(desc.methods)});
              return {extension:e,...desc}
            }
            if(ext==="webgl_lose_context"&&name==="loseContext")s.manual=target;
            const result=target[name](...values);
            if(name.startsWith("delete")&&args[0]?.ref){
              s.objects.delete(args[0].ref);
              s.refs.delete(values[0])
            }
            const index=name==="readPixels"?6:name==="getBufferSubData"?2:-1;
            if(index>=0&&ArrayBuffer.isView(values[index]))return {output:index,data:encode(values[index])};
            return pack(s,result)
          }
          globalThis.mpRelease=id=>{
            const state=contexts.get(id);
            if(state){
              contexts.delete(id);state.objects.clear();state.extensions.clear();
              state.gl.getExtension("WEBGL_lose_context")?.loseContext()
            }
          };
          globalThis.mpGL=packet=>{
            try {
              const m=JSON.parse(packet);
              if(m.op==="probe"){
                if(!probe){
                  probe={};
                  for(const type of ["webgl","webgl2"]){
                    const c=document.createElement("canvas");c.width=c.height=1;
                    const gl=c.getContext(type);
                    probe[type]=!!gl&&!gl.isContextLost();
                    gl?.getExtension("WEBGL_lose_context")?.loseContext()
                  }
                }
                return JSON.stringify(probe)
              }
              if(m.op==="create")return JSON.stringify(install(m));
              const s=contexts.get(m.id);
              if(!s)throw new TypeError("no live GL context");
              if(m.op==="status"){
                if(m.restore&&s.lost&&s.manual&&!s.requested){
                  s.requested=true;s.manual.restoreContext()
                }
                const ready=s.restored&&!s.gl.isContextLost();
                if(ready)s.restored=false;
                return JSON.stringify({restored:ready})
              }
              if(m.op!=="batch"||!Array.isArray(m.ops)||m.ops.length>512)
                throw new TypeError("bad GL batch");
              if(s.lost||s.restored||s.gl.isContextLost())return JSON.stringify({lost:true});
              let value;
              for(const cmd of m.ops){
                value=execute(s,cmd);
                if(s.gl.isContextLost())return JSON.stringify({lost:true})
              }
              if(m.export){
                const format=m.export==="image/jpeg"?"image/jpeg":"image/png";
                value=s.canvas.toDataURL(format,typeof m.quality==="number"?m.quality:0.92)
              }
              return JSON.stringify({value})
            } catch(e) {return JSON.stringify({error:String(e?.message||"GL error").slice(0,256)})}
          };
        }
        """#

    /// Proxy functions and constants are derived from the live WebKit interface.
    /// No graphics handles cross contexts. Non-query commands batch up to a
    /// frame, or until a synchronous getter, readback or export flushes them.
    static let client = #"""
        (function(native,atob,btoa){
          const constructors=Object.freeze({Uint8Array,Uint8ClampedArray,Int8Array,Int16Array,Uint16Array,
            Int32Array,Uint32Array,Float32Array,Float64Array});
          const viewOf=o=>new Uint8Array(o.buffer,o.byteOffset,o.byteLength);
          function bytesOf(o){
            const bytes=viewOf(o), parts=[];
            if(bytes.length>33554432)throw new RangeError("buffer too large");
            for(let i=0;i<bytes.length;i+=8192)parts.push(String.fromCharCode(...bytes.subarray(i,i+8192)));
            return btoa(parts.join(""))
          }
          function read(raw){
            raw=atob(raw);const result=new Uint8Array(raw.length);
            for(let i=0;i<raw.length;i++)result[i]=raw.charCodeAt(i);
            return result
          }
          function call(request){
            const packet=JSON.stringify(request);
            if(packet.length>48000000)throw new RangeError("GL packet too large");
            const out=JSON.parse(native(packet)||'{"error":"renderer offline"}');
            if(out.error)throw new Error(out.error);
            return out
          }
          function WebGLRenderingContext(){}
          function WebGL2RenderingContext(){}
          return function(canvas,type,opts,dirty,pixels){
            const id=canvas.__id,refs=new Map(),extensions=new Map();
            let ids=new WeakMap(),deleted=new WeakSet(),epoch=0;
            const options={};
            for(const k of ["alpha","depth","stencil","antialias","premultipliedAlpha","failIfMajorPerformanceCaveat","desynchronized"])
              if(opts&&k in opts)options[k]=!!opts[k];
            if(opts&&["high-performance","low-power","default"].includes(opts.powerPreference))
              options.powerPreference=opts.powerPreference;
            let desc;
            try{desc=call({op:"create",id,type,w:canvas.width,h:canvas.height,options})}catch(_){return null}
            const gl=Object.create(type==="webgl"?WebGLRenderingContext.prototype:WebGL2RenderingContext.prototype);
            let ops=[],timer,bytes=0,lost=false,closed=false,dirtyPixels=true;
            let pendingError=false,restore=false,poll,attempts=0;
            function recover(){
              clearTimeout(poll);
              if(closed||!lost||attempts>=100)return;
              attempts++;
              let status;
              try{status=call({op:"status",id,restore})}catch(_){return}
              if(!status.restored){
                poll=setTimeout(recover,Math.min(250,20+attempts*5));return
              }
              refs.clear();extensions.clear();ids=new WeakMap();deleted=new WeakSet();epoch++;
              lost=false;restore=false;pendingError=false;
              ops.push(["","resize",[canvas.width,canvas.height]]);
              dirtyPixels=true;dirty();schedule();
              canvas._contextEvent("webglcontextrestored")
            }
            function lose(terminal=false){
              if(closed||lost)return;
              lost=true;pendingError=true;attempts=0;
              clearTimeout(timer);timer=undefined;ops=[];bytes=0;
              poll=setTimeout(()=>{
                if(closed)return;
                canvas._contextEvent("webglcontextlost");
                if(!terminal)recover()
              },0)
            }
            const wire=v=>{
              if(v==null||typeof v==="number"||typeof v==="boolean")return v;
              if(typeof v==="string"){bytes+=v.length;return v}
              if(ids.has(v))return {ref:ids.get(v)};
              if(Array.isArray(v)){
                if(v.length>1048576||!v.every(x=>typeof x==="number"||typeof x==="string"))
                  throw new TypeError("invalid GL array");
                bytes+=v.length*12;return v.slice()
              }
              if(Object.prototype.toString.call(v)==="[object ArrayBuffer]")v=new Uint8Array(v);
              if(ArrayBuffer.isView(v)){
                bytes+=v.byteLength;
                const kind=Object.prototype.toString.call(v).slice(8,-1);
                return {bytes:bytesOf(v),kind:Object.hasOwn(constructors,kind)?kind:"Uint8Array"}
              }
              if(v._h||v.data&&ArrayBuffer.isView(v.data)){
                const image=v._h?pixels(v):{w:v.width,h:v.height,bytes:bytesOf(v.data)};
                bytes+=image.bytes.length;
                return {...image,image:true,kind:"Uint8ClampedArray"}
              }
              throw new TypeError("invalid or foreign WebGL object")
            };
            function unpack(v){
              if(!v||typeof v!=="object")return v;
              if(Array.isArray(v))return v.map(unpack);
              if(v.ref){
                if(!refs.has(v.ref)){
                  const obj=Object.create(null);
                  Object.defineProperty(obj,Symbol.toStringTag,{value:v.className});
                  ids.set(obj,v.ref);refs.set(v.ref,obj)
                }
                return refs.get(v.ref)
              }
              if(v.extension){
                if(!extensions.has(v.extension))extensions.set(v.extension,install({},v,v.extension));
                return extensions.get(v.extension)
              }
              if(v.kind&&Object.hasOwn(constructors,v.kind))return new constructors[v.kind](read(v.bytes).buffer);
              return v
            }
            function run(output,quality){
              if(closed||lost)throw new Error("WebGL context lost");
              clearTimeout(timer);timer=undefined;
              const batch=ops;ops=[];bytes=0;
              try{
                const result=call({op:"batch",id,ops:batch,export:output,quality});
                if(result.lost){lose();return null}
                return result.value
              }catch(e){if(/offline|no live GL/.test(e.message))lose(true);throw e}
            }
            function schedule(){
              if(ops.length>=500||bytes>1048576)run();
              else if(timer===undefined)timer=setTimeout(()=>{if(!closed&&!lost&&ops.length)run()},16)
            }
            function install(target,description,ext){
              const generation=epoch;
              for(const [key,value] of Object.entries(description.constants))
                Object.defineProperty(target,key,{value,enumerable:true});
              for(const name of description.methods){
                target[name]=function(...args){
                  if(name==="isContextLost"&&(closed||lost))return true;
                  if(name==="getError"&&(closed||lost)){
                    const error=pendingError?0x9242:0;pendingError=false;return error
                  }
                  if(closed||ext&&generation!==epoch)return null;
                  if(ext==="webgl_lose_context"&&name==="restoreContext"){
                    if(lost){restore=true;attempts=0;clearTimeout(poll);poll=setTimeout(recover,10)}
                    return
                  }
                  if(lost)return null;
                  if(name==="getExtension"&&extensions.has(String(args[0]).toLowerCase()))
                    return extensions.get(String(args[0]).toLowerCase());
                  if(deleted.has(args[0])){
                    if(name.startsWith("is"))return false;
                    if(name.startsWith("delete"))return
                  }
                  ops.push([ext,name,args.map(wire)]);
                  if(ext==="webgl_lose_context"&&name==="loseContext"){run();return}
                  if(name.startsWith("delete")&&ids.has(args[0])){
                    refs.delete(ids.get(args[0]));deleted.add(args[0])
                  }
                  if(/^(clear|draw|blitFramebuffer|invalidateFramebuffer)/.test(name)){dirtyPixels=true;dirty()}
                  if(/^(create|get|is|check|readPixels|clientWaitSync|fenceSync|finish|flush|makeXRCompatible)/.test(name)){
                    const result=run();
                    if(lost&&name==="isContextLost")return true;
                    if(lost&&name==="getError"){pendingError=false;return 0x9242}
                    if(result&&typeof result.output==="number"){
                      const dst=viewOf(args[result.output]),data=read(result.data);
                      if(dst.length!==data.length)throw new RangeError("unexpected GL readback");
                      dst.set(data);return
                    }
                    return unpack(result)
                  }
                  schedule()
                }
              }
              return target
            }
            install(gl,desc,"");
            Object.defineProperties(gl,{canvas:{get:()=>canvas},drawingBufferWidth:{get:()=>canvas.width},
              drawingBufferHeight:{get:()=>canvas.height},[Symbol.toStringTag]:{value:type==="webgl"?"WebGLRenderingContext":"WebGL2RenderingContext"}});
            return {type,gl,
              resize(w,h){if(closed||lost)return;ops.push(["","resize",[w,h]]);dirtyPixels=true;dirty();schedule()},
              export(t,q){return run(t==="image/jpeg"||t==="image/jpg"?"image/jpeg":"image/png",q)},
              sync(){if(dirtyPixels&&!closed&&!lost){const img=run("image/png");dirtyPixels=false;return img}},
              close(){closed=true;clearTimeout(poll);clearTimeout(timer);ops=[];refs.clear();extensions.clear()}
            }
          }
        })(__ltGPU,atob,btoa)
        """#
}
