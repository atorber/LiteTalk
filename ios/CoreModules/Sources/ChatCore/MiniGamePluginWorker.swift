#if canImport(WebKit) && canImport(SwiftUI)
/// Runs in a dedicated Worker, never in the game world. This function is
/// self-contained: the bootstrap sends the validated module table and a private
/// MessagePort. No WK message handler, host modules, login data or storage.
enum MiniGamePluginWorker {
    static let source = #"""
        function pluginWorker(){
          "use strict";
          function fault(code){const e=new Error("Game plugin unavailable");e.__ltCode=code;throw e}
          function invalid(code=3){fault(code)}
          function keyOK(key){
            return typeof key==="string"&&/^[A-Za-z_$][A-Za-z0-9_$]{0,95}$/.test(key)&&
              !["constructor","prototype","__proto__","then","caller","callee","arguments"].includes(key)
          }
          // The page policy already forbids network connections outside local
          // schemes. Plugins also have no use for direct local scheme access.
          function limitWorker(){
            for(const name of ["fetch","XMLHttpRequest","WebSocket","EventSource","importScripts",
                  "Worker","SharedWorker","BroadcastChannel","indexedDB","caches","postMessage"]){
              for(let obj=self;obj;obj=Object.getPrototypeOf(obj)){
                if(Object.prototype.hasOwnProperty.call(obj,name)){
                  try{Object.defineProperty(obj,name,{value:undefined,writable:false,configurable:false})}
                  catch(_){if(typeof obj[name]!=="undefined")invalid()}
                }
              }
            }
          }
          \#(MiniGameWorkerSource.timerScope)
          function environment(info){
            const wx=Object.create(null),game=Object.create(null),events=new Map();
            const clone=value=>JSON.parse(JSON.stringify(value));
            let hidden=info.hidden;
            const gameTimers=installGameTimers(game,hidden);
            for(const name of ["Show","Hide","WindowResize","Error","MemoryWarning"]){
              const set=new Set();events.set(name,set);
              wx["on"+name]=fn=>{if(typeof fn==="function")set.add(fn)};
              wx["off"+name]=fn=>{if(fn)set.delete(fn);else set.clear()}
            }
            for(const [name,key] of Object.entries({getSystemInfoSync:"system",getWindowInfo:"window",
                getAppBaseInfo:"app",getDeviceInfo:"device",getMenuButtonBoundingClientRect:"menu"}))
              wx[name]=()=>clone(info[key]);
            wx.env=Object.freeze({USER_DATA_PATH:"wxfile://usr"});
            wx.getPerformance=()=>performance;
            wx.canIUse=name=>typeof wx[name]==="function";
            wx.getExptInfoSync=()=>({});
            wx.triggerGC=()=>{};wx.reportEvent=()=>{};wx.reportUserBehaviorBranchAnalytics=()=>{};
            const noopLog={log(){},debug(){},info(){},warn(){},error(){},setFilterMsg(){},addFilterMsg(){},in(){},tag(){return noopLog}};
            wx.getRealtimeLogManager=()=>noopLog;wx.getLogManager=()=>noopLog;
            const frames=new Map();
            let next=0;
            function tick(id){
              const f=frames.get(id);
              if(!f||hidden)return;
              f.timer=setTimeout(()=>{
                if(!frames.has(id)||hidden)return;
                frames.delete(id);f.fn(performance.now())
              },16)
            }
            function frame(fn){
              if(typeof fn!=="function")invalid();
              const id=++next;frames.set(id,{fn,timer:0});tick(id);return id
            }
            function cancel(id){clearTimeout(frames.get(id)?.timer);frames.delete(id)}
            if(typeof OffscreenCanvas==="function"){
              wx.createOffscreenCanvas=(opts={})=>{
                const w=opts.width??info.window.windowWidth,h=opts.height??info.window.windowHeight;
                if(!(w>0&&h>0&&w<=4096&&h<=4096&&w*h<=4194304))invalid();
                const canvas=new OffscreenCanvas(w,h);
                canvas.requestAnimationFrame=frame;canvas.cancelAnimationFrame=cancel;
                return canvas
              };
              wx.createCanvas=()=>wx.createOffscreenCanvas()
            }
            const isIOS=info.device?.platform==="ios";
            wx.isHighPerformanceMode=()=>isIOS;
            Object.assign(game,{GameGlobal:game,global:game,window:game,globalThis:game,self:game,wx,
              customEnv:Object.freeze({wx}),requireHostModule:invalid,requireMiniProgram:invalid,
              requirePlugin:invalid,requestAnimationFrame:frame,cancelAnimationFrame:cancel,
              isIOSHighPerformanceMode:isIOS,isIOSHighPerformanceModePlus:isIOS,isWKWebView:true,
              console:self.console,TextDecoder:self.TextDecoder,TextEncoder:self.TextEncoder,
              innerWidth:info.window.windowWidth,innerHeight:info.window.windowHeight,
              devicePixelRatio:info.window.pixelRatio});
            return {game,update(data){
              const emit=(key,payload)=>{for(const fn of events.get(key))fn(clone(payload))};
              if(data.op==="size"){
                const {windowWidth,windowHeight}=data.value;
                Object.assign(info.window,{windowWidth,windowHeight});
                Object.assign(info.system,{windowWidth,windowHeight});
                game.innerWidth=windowWidth;game.innerHeight=windowHeight;
                emit("WindowResize",{windowWidth,windowHeight});return
              }
              if(hidden===data.hidden)return;
              hidden=data.hidden;
              gameTimers.visibility(hidden);
              if(hidden)for(const f of frames.values())clearTimeout(f.timer);
              else for(const id of frames.keys())tick(id);
              emit(hidden?"Hide":"Show",{})
            }}
          }
          function evaluate(packet,game){
            const {entry,provider,sources,moduleEntry}=packet;
            const cache=new Map(),registry=new Map();
            let pluginFactory,registeredMain,providerRoot;
            if(moduleEntry!==undefined&&(entry!=="plugin.js"||typeof moduleEntry!=="string"||
               !moduleEntry.endsWith(".js")||moduleEntry===entry||Object.hasOwn(sources,moduleEntry)))invalid();
            function canonical(raw,parent=""){
              if(typeof raw!=="string"||!raw||raw.length>512)invalid(5);
              if(packet.root&&raw.startsWith(packet.root))raw=raw.slice(packet.root.length);
              if(packet.mount){
                for(const base of [packet.mount+"/","/"+packet.mount+"/"]){
                  if(!raw.startsWith(base))continue;
                  raw=raw.slice(base.length);
                  if(raw.startsWith("__")||raw.startsWith("/")||raw.split("/").includes(".."))invalid(5);
                  break
                }
              }
              // Bundled define/require names can be provider URLs or either
              // spelling of the platform mount. Never strip another provider.
              const roots=["plugin-private://","plugin://","__plugin__/","/__plugin__/",
                           "__plugins__/","/__plugins__/"];
              for(const scheme of roots){
                if(!raw.startsWith(scheme))continue;
                const prefix=scheme+provider+"/";
                if(!raw.startsWith(prefix)||raw.slice(prefix.length).split("/").includes(".."))invalid(5);
                raw=raw.slice(prefix.length);
                break
              }
              if(/[\\:%?#\u0000-\u001f]/.test(raw)||raw.startsWith("/"))invalid(5);
              const parts=raw.startsWith(".")?parent.split("/").slice(0,-1):[];
              for(const p of raw.split("/")){
                if(p===".")continue;
                if(p===".."){if(!parts.length)invalid(5);parts.pop()}
                else if(!p)invalid(5);else parts.push(p)
              }
              if(!parts.length||parts[0].startsWith("__"))invalid(5);
              return parts.join("/")
            }
            function define(name,deps,maybeFn){
              const fn=typeof deps==="function"?deps:maybeFn;
              const trimmed=typeof name==="string"?name.replace(/\/$/,""):"";
              // Bundles can also register a provider root (without a path).
              // It is a forwarding factory, never a globally importable path.
              if(moduleEntry!==undefined&&(trimmed==="__plugin__/"+provider||trimmed==="__plugins__/"+provider||
                 trimmed==="/__plugin__/"+provider||trimmed==="/__plugins__/"+provider)){
                if(providerRoot||typeof fn!=="function")invalid(6);
                providerRoot=fn;
                return
              }
              const path=canonical(name);
              if(path.endsWith(".json"))invalid(5);
              if(typeof fn!=="function"||registry.size>=4096||registry.has(path))invalid(5);
              if(moduleEntry!==undefined){
                if(path===entry)invalid(6);
                if(path===moduleEntry||path+".js"===moduleEntry){
                  const scopedName=trimmed.replace(/^\//,"");
                  if(scopedName!=="__plugin__/"+provider+"/"+path&&scopedName!=="__plugins__/"+provider+"/"+path)invalid(6);
                  registeredMain=name;
                  if(path+".js"===moduleEntry&&!registry.has(moduleEntry))registry.set(moduleEntry,fn)
                }
              }
              registry.set(path,fn)
            }
            function definePlugin(id,fn){
              if(typeof id!=="string"||
                  ![provider,"plugin://"+provider,"plugin-private://"+provider,
                    "__plugin__/"+provider,"/__plugin__/"+provider,
                    "__plugins__/"+provider,"/__plugins__/"+provider].includes(id.replace(/\/$/,""))||
                  pluginFactory||typeof fn!=="function")invalid(6);
              pluginFactory=fn
            }
            function load(id,parent=""){
              const base=canonical(id,parent);
              const key=[base,base+".js",base+".json",base+"/index.js"].find(k=>registry.has(k)||Object.hasOwn(sources,k));
              if(!key)invalid(5);
              if(cache.has(key))return cache.get(key).exports;
              const mod={id:key,exports:{},loaded:false};
              const local=name=>load(name,key);
              mod.require=local;cache.set(key,mod);
              try{
                if(key.endsWith(".json")){
                  if(!Object.hasOwn(sources,key))invalid(5);
                  mod.exports=JSON.parse(sources[key],(key,value)=>{
                    if(["constructor","prototype","__proto__"].includes(key))invalid(5);
                    return value
                  });
                  mod.loaded=true;return mod.exports
                }
                const fn=registry.get(key)||Function("game",
                  "with(game){return function(require,module,exports,define,definePlugin,__filename,__dirname){\n"+
                  sources[key]+"\n}}")(game);
                fn.call(mod.exports,local,mod,mod.exports,define,definePlugin,key,key.split("/").slice(0,-1).join("/"));
                mod.loaded=true;
                return mod.exports
              }catch(e){cache.delete(key);throw e}
            }
            Object.assign(game,{define,definePlugin,require:load});
            let exports=load(entry);
            if(moduleEntry!==undefined&&!pluginFactory){
              // The filename alone is not enough. Never substitute the
              // container's exports or guess a module in another namespace.
              if(!registeredMain||!registry.has(moduleEntry))invalid(6);
              if(!providerRoot)return load(registeredMain);
              let linked=false;
              const forward=name=>{
                // The generated root uses the bare provider prefix only on
                // this edge. Do not give ordinary require() a new namespace.
                const key=name===provider+"/"+moduleEntry?moduleEntry:canonical(name);
                if(key!==moduleEntry&&key+".js"!==moduleEntry)invalid(6);
                linked=true;
                return load(registeredMain)
              };
              const root={exports:{},require:forward};
              providerRoot.call(root.exports,forward,root,root.exports);
              if(!linked)invalid(6);
              return root.exports
            }
            if(pluginFactory){
              const mod={exports:{}};
              pluginFactory(define,load,mod,mod.exports,game,game.wx,undefined,undefined,undefined,undefined,
                undefined,undefined,console,invalid);
              exports=mod.exports
            }else if(registry.has(entry)&&!Object.keys(exports).length&&typeof exports!=="function"){
              cache.delete(entry);exports=load(entry)
            }
            return exports
          }
          // Only small data values and callback IDs leave the plugin. In
          // particular, plugin objects and functions stay in their own realm.
          function dataValue(value){
            if(value===undefined||value===null)return null;
            const text=JSON.stringify(value,(k,v)=>{
              if(k==="__proto__"||k==="prototype"||k==="constructor"||typeof v==="function")invalid();
              return v
            });
            if(!text||text.length>262144)invalid();
            return JSON.parse(text)
          }
          function surface(instance){
            if(typeof instance?.getCanvas!=="function")return null;
            try{
              const view=instance.getCanvas(),canvas=view?.canvas;
              if(!canvas)return null;
              const w=canvas.width,h=canvas.height;
              if(!(w>0&&h>0&&w<=4096&&h<=4096&&w*h<=4194304))return null;
              const ctx=canvas.getContext("2d");
              if(!ctx)return null;
              const pixels=ctx.getImageData(0,0,w,h).data.buffer;
              return {pixels,w,h,x:view.x??0,y:view.y??0,width:view.width??w,height:view.height??h}
            }catch(_){return null}
          }
          function methods(obj){
            const names=new Set();
            for(let p=obj,depth=0;p&&p!==Object.prototype&&p!==Function.prototype&&depth<8;
                p=Object.getPrototypeOf(p),depth++){
              for(const key of Object.getOwnPropertyNames(p)){
                if(keyOK(key)&&typeof Object.getOwnPropertyDescriptor(p,key)?.value==="function")names.add(key);
                if(names.size>256)invalid()
              }
            }
            return [...names]
          }
          \#(MiniGameWorkerSource.source)
          // A compiled plugin can consult the SDK's pluginEnv.customEnv.wx
          // during module initialization, before the page binds its options.
          // Everything here is worker-local. No host request or storage API.
          function installPluginEnv(game,packet,info,custom){
            const fields=info.publicInfo,api=Object.assign(Object.create(null),game.wx);
            const context=Object.create(custom),listeners=new Set();
            Object.defineProperty(context,"wx",{value:api,enumerable:true});
            game.pluginEnv=Object.freeze({platform:info.device.platform,customEnv:context});
            const options={path:"game.js",query:{}};
            if(fields.scene!==undefined)options.scene=fields.scene;
            api.getLaunchOptionsSync=()=>JSON.parse(JSON.stringify(options));
            if(fields.miniProgram)api.getAccountInfoSync=()=>({
              miniProgram:{...fields.miniProgram},plugin:{appId:packet.provider}
            });
            function deliver(options,method,data){
              const result={...data,errMsg:method+":ok"};
              if(!["success","fail","complete"].some(k=>typeof options?.[k]==="function"))
                return Promise.resolve(result);
              queueMicrotask(()=>{
                try{if(typeof options.success==="function")options.success(result)}
                finally{if(typeof options.complete==="function")options.complete(result)}
              })
            }
            api.getSystemInfo=o=>deliver(o,"getSystemInfo",game.wx.getSystemInfoSync());
            api.getNetworkType=o=>deliver(o,"getNetworkType",fields.network);
            api.onNetworkStatusChange=fn=>{if(typeof fn==="function"&&listeners.size<128)listeners.add(fn)};
            api.offNetworkStatusChange=fn=>{if(fn==null)listeners.clear();else listeners.delete(fn)};
            api.canIUse=name=>typeof api[name]==="function";
            return next=>{
              const before=fields.network;
              fields.network=next;
              if(next.networkType===before.networkType&&next.isConnected===before.isConnected)return;
              for(const fn of Array.from(listeners))fn({...next})
            }
          }
          function start(port,packet,info){
            if(packet.role==="worker"||packet.role==="shared")return startContext(port,packet,info);
            const post=port.postMessage.bind(port);
            const {game,update}=environment(info);
            let bound=false;
            const custom=Object.create(null);
            custom.wx=game.wx;
            game.customEnv=custom;
            game.requireHostModule=name=>{
              if(!bound||!keyOK(name)||!Object.hasOwn(custom,name))invalid();
              return custom[name]
            };
            const updateNetwork=packet.moduleEntry&&info.publicInfo?installPluginEnv(game,packet,info,custom):null;
            const exported=evaluate(packet,game);
            if(!exported||!["function","object"].includes(typeof exported))invalid(7);
            const refs=new Map(),callbacks=new Map(),inFlight=new Set(),latest=new Map();
            let nextExportRef=100000;
            const roots=new Map(),constants=Object.create(null),objects=Object.create(null);
            if(typeof exported==="function")roots.set("",exported);
            for(const key of Object.getOwnPropertyNames(exported)){
              if(!keyOK(key)||key==="__esModule"||
                 (typeof exported==="function"&&["name","length"].includes(key)))continue;
              const value=exported[key];
              if(typeof value==="function"){roots.set(key,value);continue}
              if(value&&typeof value==="object"&&!Array.isArray(value)){
                try{constants[key]=dataValue(value);continue}catch(_){}
                const objMethods=methods(value);
                if(objMethods.length&&refs.size<128){
                  const refId="exp_"+(++nextExportRef);
                  refs.set(refId,value);
                  const objConstants=Object.create(null);
                  for(const prop of Object.getOwnPropertyNames(value)){
                    if(!keyOK(prop)||objMethods.includes(prop))continue;
                    try{
                      const v=value[prop];
                      if(v!==undefined&&typeof v!=="function")objConstants[prop]=dataValue(v);
                    }catch(_){}
                  }
                  objects[key]={id:refId,keys:objMethods,constants:objConstants};
                }
                continue;
              }
              if(value!==undefined){try{constants[key]=dataValue(value)}catch(_){}}
            }
            const totalExports=roots.size+Object.keys(objects).length+Object.keys(constants).length;
            if(!totalExports)invalid(7);
            if(totalExports>512)invalid(7);
            function emit(id,owner,args,draw){
              if(draw&&inFlight.has(owner)){latest.set(owner,{id,args});return}
              const picture=draw?surface(refs.get(owner)):null;
              if(picture)inFlight.add(owner);
              post({op:"emit",id,owner,args,picture},picture?[picture.pixels]:[])
            }
            function decode(value,owner,draw){
              if(!value||typeof value!=="object")return value;
              if(Object.hasOwn(value,"__ltCallback")){
                const id=value.__ltCallback;
                if(!callbacks.has(id)){
                  if(callbacks.size>=512)invalid();
                  callbacks.set(id,(...args)=>emit(id,owner,dataValue(args),draw))
                }
                return callbacks.get(id)
              }
              if(Array.isArray(value))return value.map(v=>decode(v,owner,draw));
              const result=Object.create(null);
              for(const key of Object.keys(value))result[key]=decode(value[key],owner,draw);
              return result
            }
            function failed(action){
              post({op:"failure",id:action.id,owner:action.owner,request:action.request})
            }
            function act(action){
              const {op,owner,id,key,request}=action;
              const draw=key==="on"&&["render","ready"].includes(action.args[0]);
              const args=decode(action.args,owner||id,draw);
              let value;
              if(op==="root"){
                const fn=roots.get(key);
                if(!fn)invalid();
                value=action.construct?Reflect.construct(fn,args):Reflect.apply(fn,exported,args)
              }else{
                const object=refs.get(owner);
                if(!object||!keyOK(key)||!methods(object).includes(key))invalid();
                value=Reflect.apply(object[key],object,args)
              }
              if(id){
                if(refs.size>=128||refs.has(id)||!value||typeof value!=="object"||typeof value.then==="function")invalid();
                refs.set(id,value);
                post({op:"reference",id,keys:methods(value)});
                return
              }
              if(request){
                Promise.resolve(value).then(result=>{
                  post({op:"reply",request,value:refs.get(owner)===result?null:dataValue(result)})
                }).catch(()=>failed(action))
              }else if(value&&typeof value.then==="function"){
                Promise.resolve(value).catch(()=>failed(action))
              }
            }
            port.onmessage=event=>{
              const message=event.data;
              try{
                if(message.op==="bind"&&!bound){
                  for(const [name,value] of Object.entries(message.values)){
                    if(!keyOK(name)||name==="wx")invalid();
                    custom[name]=value
                  }
                  Object.freeze(custom);bound=true
                }else if(message.op==="batch"){
                  for(const action of message.items){
                    try{act(action)}catch(_){failed(action)}
                  }
                }else if(message.op==="frame"){
                  const owner=message.id;
                  inFlight.delete(owner);
                  const job=latest.get(owner);
                  if(job){latest.delete(owner);emit(job.id,owner,job.args,true)}
                }else if(message.op==="network")updateNetwork?.(message.value);
                else if(message.op==="visibility"||message.op==="size")update(message)
              }catch(_){post({op:"fault"})}
            };
            post({op:"ready",keys:[...roots.keys()],constants,objects})
          }
          self.addEventListener("message",event=>{
            const port=event.ports[0];
            try{limitWorker();start(port,event.data.packet,event.data.info)}
            catch(e){const code=e?.__ltCode||(e instanceof SyntaxError?8:4);port.postMessage({op:"fault",code})}
          },{once:true})
        }
        """#
}
#endif
