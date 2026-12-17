#if canImport(WebKit) && canImport(SwiftUI)
/// Owns the page end of each isolated plugin. Construction and manager getters
/// return local handles so that a listener can be registered in the same turn.
/// Only a worker reply can deliver data, events or a canvas. Never synthesize
/// service results when a dependency is absent or an isolated call fails.
enum MiniGamePluginBridge {
    static let source = #"""
        \#(MiniGamePluginWorker.source)
        function gamePlugins(host,wx,info,packets,unavailable,game,onPluginError){
          const modules=new Map(),gameContextAliases=new Set(),enginePlugins=new Map(),channels=new Set(),bindingsByName=new Map(),codes=packets.map(()=>1);
          let hostRequire=null;
          let closed=false;
          const denied=()=>unavailable(-3);
          function details(source,keys){
            const out={};
            for(const key of keys)if(source&&source[key]!=null)out[key]=source[key];
            return out
          }
          const screenKeys=["windowWidth","windowHeight","screenWidth","screenHeight","pixelRatio",
            "statusBarHeight","safeArea","screenTop"];
          const deviceKeys=["brand","model","platform","system"];
          const appKeys=["SDKVersion","version","language","theme","fontSizeSetting"];
          const environment={
            window:details(info.window,screenKeys),device:details(info.device,deviceKeys),
            app:details(info.app,appKeys),menu:details(info.menu,["width","height","top","left","right","bottom"]),
            system:details(info.system,[...screenKeys,"devicePixelRatio",...deviceKeys,...appKeys]),hidden:!!info.hidden
          };
          // Only the compiled provider realm gets these public fields. Do
          // not pass the launch object, account, referrer, ticket or query.
          function networkState(value){
            const type=value?.networkType,connected=value?.isConnected;
            const networkType=["wifi","2g","3g","4g","5g","ethernet","none"].includes(type)?type:"unknown";
            return typeof connected==="boolean"?{networkType,isConnected:connected}:{networkType}
          }
          function compiledEnvironment(){
            const app=info.account?.miniProgram;
            const fields={network:networkState(info.network)};
            if(/^wx[0-9a-f]{16}$/.test(app?.appId||"")&&["release","trial","develop"].includes(app.envVersion)&&
               typeof app.version==="string"&&/^\d{1,10}$/.test(app.version))
              fields.miniProgram=details(app,["appId","version","envVersion"]);
            const scene=info.launch?.scene;
            if(Number.isInteger(scene)&&scene>0&&scene<=65535)fields.scene=scene;
            return {...environment,publicInfo:fields}
          }
          function launch(packet,index){
            return new Promise(resolve=>{
              let worker,url,port,timer,live=true,ready=false,serial=0;
              const refs=new Map(),pending=new Map(),callbacks=new Map(),bindings=new WeakMap();
              const error=()=>new Error("Game plugin unavailable");
              function settle(code){
                clearTimeout(timer);
                if(url){URL.revokeObjectURL(url);url=null}
                codes[index]=code;resolve()
              }
              function notify(ref){
                if(!ref||ref.notifying)return;
                ref.notifying=true;
                try{for(const fn of ref.errors)try{fn({errMsg:"requirePlugin:fail isolated call"})}catch(_){}}
                finally{ref.notifying=false}
              }
              function stop(code=3){
                if(!live)return;
                live=false;channels.delete(channel);modules.delete(packet.alias);bindingsByName.delete(packet.alias);
                port?.close();worker?.terminate();
                if(!ready)settle(code);
                for(const request of pending.values()){clearTimeout(request.timer);request.reject(error())}
                pending.clear();
                if(!closed&&ready)for(const ref of refs.values())notify(ref);
                refs.clear();callbacks.clear()
              }
              const channel={stop,compiled:!!packet.moduleEntry,send:data=>{if(live&&port)port.postMessage(data)}};
              channels.add(channel);
              // Callback identities are local to a registration, including its
              // event and receiver. off(name, fn) addresses the original fn.
              function encode(args,owner,key){
                const group=owner+":"+key.replace(/^off/,"on")+":"+
                  (typeof args[0]==="string"?args[0].slice(0,64):"");
                const handles=new WeakSet();
                const text=JSON.stringify(args,function(k,value){
                  if(k==="__ltCallback"&&handles.has(this))return value;
                  if(["__ltCallback","__proto__","constructor","prototype"].includes(k))denied();
                  if(typeof value!=="function")return value;
                  let map=bindings.get(value);
                  if(!map){map=new Map();bindings.set(value,map)}
                  if(!map.has(group)){
                    if(callbacks.size>=512)denied();
                    const id=++serial;map.set(group,id);callbacks.set(id,value)
                  }
                  const handle={__ltCallback:map.get(group)};
                  handles.add(handle);return handle
                });
                if(text.length>262144)denied();
                return JSON.parse(text)
              }
              // Submit new Factory(...), on(...), etc. together, in order;
              // an isolated timer cannot run between two calls in this batch.
              let queue=[];
              function enqueue(action){
                if(!live||queue.length>=256)denied();
                if(!queue.length)queueMicrotask(()=>{
                  const items=queue;queue=[];
                  if(live)try{port.postMessage({op:"batch",items})}catch(_){stop()}
                });
                queue.push(action)
              }
              function request(action){
                const id=++serial;
                if(pending.size>=128)denied();
                enqueue({...action,request:id});
                const promise=new Promise((resolve,reject)=>{
                  const timer=setTimeout(()=>{pending.delete(id);reject(error())},5000);
                  pending.set(id,{timer,resolve,reject})
                });
                // Mutators may be used as fire-and-forget. A caller awaiting
                // this promise still receives the actual rejection.
                promise.catch(()=>{});return promise
              }
              function reference(action){
                if(refs.size>=128)denied();
                const id=++serial,ref={id,errors:new Set(),keys:null,methods:new Map(),picture:null};
                enqueue({...action,id});refs.set(id,ref);
                function invoke(key,args){
                  if(!live||ref.failed)denied();
                  if(key==="getCanvas")return ref.picture;
                  if(key==="getTouchEventHandler"&&ref.touch)return ref.touch;
                  if(key==="on"&&args[0]==="error"&&typeof args[1]==="function")ref.errors.add(args[1]);
                  if(key==="off"&&args[0]==="error"){
                    if(args[1])ref.errors.delete(args[1]);else ref.errors.clear()
                  }
                  const call={op:"method",owner:id,key,args:encode(args,id,key)};
                  if(key==="getRankManager"||key==="getTouchEventHandler"){
                    const handle=reference(call);
                    if(key==="getTouchEventHandler")ref.touch=handle;
                    return handle
                  }
                  if(/^(on|off|once)($|[A-Z])|^touch(Start|Move|End|Cancel)Handler$/.test(key)){
                    enqueue(call);return
                  }
                  return request(call)
                }
                return new Proxy(Object.create(null),{
                  get(_,key){
                    if(typeof key!=="string"||["then","constructor","__proto__","prototype","toJSON"].includes(key))
                      return undefined;
                    // A factory and its first call often share the same JS turn.
                    // Queue only bounded public names until the Worker responds;
                    // it checks the actual receiver and method before every call.
                    if(ref.keys?!ref.keys.has(key):
                       (!/^[A-Za-z_$][A-Za-z0-9_$]{0,95}$/.test(key)||key.startsWith("__")||
                        key==="caller"||key==="callee"||key==="arguments"||Object.hasOwn(Object.prototype,key)))
                      return undefined;
                    if(!ref.methods.has(key)){
                      if(ref.methods.size>=256)denied();
                      ref.methods.set(key,(...args)=>invoke(key,args))
                    }
                    return ref.methods.get(key)
                  }
                })
              }
              function preboundProxy(refId,keys,constants){
                const ref={id:refId,errors:new Set(),keys:new Set(keys),methods:new Map(),picture:null};
                refs.set(refId,ref);
                function invoke(key,args){
                  if(!live||ref.failed)denied();
                  if(key==="getCanvas")return ref.picture;
                  if(key==="getTouchEventHandler"&&ref.touch)return ref.touch;
                  if(key==="on"&&args[0]==="error"&&typeof args[1]==="function")ref.errors.add(args[1]);
                  if(key==="off"&&args[0]==="error"){
                    if(args[1])ref.errors.delete(args[1]);else ref.errors.clear()
                  }
                  const call={op:"method",owner:refId,key,args:encode(args,refId,key)};
                  if(key==="getRankManager"||key==="getTouchEventHandler"){
                    const handle=reference(call);
                    if(key==="getTouchEventHandler")ref.touch=handle;
                    return handle
                  }
                  if(/^(on|off|once)($|[A-Z])|^touch(Start|Move|End|Cancel)Handler$/.test(key)){
                    enqueue(call);return
                  }
                  return request(call)
                }
                return new Proxy(Object.create(null),{
                  get(_,key){
                    if(typeof key!=="string"||["then","constructor","__proto__","prototype","toJSON"].includes(key))
                      return undefined;
                    if(constants&&Object.hasOwn(constants,key))return constants[key];
                    if(!ref.keys.has(key))return undefined;
                    if(!ref.methods.has(key)){
                      if(ref.methods.size>=256)denied();
                      ref.methods.set(key,(...args)=>invoke(key,args))
                    }
                    return ref.methods.get(key)
                  }
                })
              }
              function exportsOf(message){
                const wrap=key=>function(...args){
                  const action={op:"root",key,args:encode(args,0,key),construct:!!new.target};
                  return new.target||key===""||key==="default"?reference(action):request(action)
                };
                const out=message.keys.includes("")?wrap(""):Object.create(null);
                for(const key of message.keys)if(key)out[key]=wrap(key);
                for(const [key,value] of Object.entries(message.constants||{}))out[key]=value;
                for(const [key,desc] of Object.entries(message.objects||{})){
                  out[key]=preboundProxy(desc.id,desc.keys||[],desc.constants)
                }
                return out
              }
              function picture(ref,p){
                const {w,h,pixels,x,y,width,height}=p;
                if(!Number.isInteger(w)||!Number.isInteger(h)||w<=0||h<=0||w>4096||h>4096||
                    w*h>4194304||pixels?.byteLength!==w*h*4||![x,y,width,height].every(Number.isFinite))return;
                // Never consume the main game's first canvas or signal its
                // first paint just because an isolated plugin drew something.
                const canvas=ref.picture?.canvas||host.document.createElement("canvas");
                if(canvas.width!==w)canvas.width=w;
                if(canvas.height!==h)canvas.height=h;
                const image=new ImageData(new Uint8ClampedArray(pixels),w,h);
                canvas.getContext("2d").putImageData(image,0,0);
                ref.picture={canvas,x,y,width,height}
              }
              function receive(message){
                if(!live)return;
                if(message.op==="fault"){stop(Number.isInteger(message.code)?message.code:3);return}
                if(!ready){
                  if(message.op!=="ready"){stop();return}
                  modules.set(packet.alias,exportsOf(message));
                  bindingsByName.set(packet.alias,channel);ready=true;settle(0);return
                }
                const ref=refs.get(message.owner||message.id);
                if(message.op==="reference"&&ref){
                  ref.keys=new Set(message.keys);return
                }
                if(message.op==="emit"){
                  if(message.picture){
                    try{if(ref)picture(ref,message.picture)}
                    finally{channel.send({op:"frame",id:message.owner})}
                  }
                  const callback=callbacks.get(message.id);
                  if(callback)queueMicrotask(()=>{if(live)callback(...message.args)});
                  return
                }
                const result=pending.get(message.request);
                if(result){
                  clearTimeout(result.timer);pending.delete(message.request);
                  if(message.op==="reply")result.resolve(message.value);else result.reject(error())
                }
                if(message.op==="failure"){
                  if(message.id&&refs.has(message.id))refs.get(message.id).failed=true;
                  if(!ref?.failed||message.id)notify(ref)
                }
              }
              try{
                url=URL.createObjectURL(new Blob(["(",pluginWorker.toString(),")()"],{type:"text/javascript"}));
                worker=new Worker(url);
                const link=new MessageChannel();
                port=link.port1;
                port.onmessage=e=>{try{receive(e.data)}catch(_){stop()}};
                port.onmessageerror=()=>stop();
                worker.onerror=e=>{e.preventDefault();stop()};
                timer=setTimeout(()=>stop(2),1800);
                worker.postMessage({packet,info:channel.compiled?compiledEnvironment():environment},[link.port2])
              }catch(_){stop(1)}
            })
          }
          function evaluateInGameContext(packet,scope=game,fallbackRequire=null){
            const {entry,provider,sources,moduleEntry}=packet;
            const cache=new Map(),registry=new Map();
            let pluginFactory,registeredMain,providerRoot;
            function failCode(code){const e=new Error("Game plugin unavailable");e.__ltCode=code;throw e}
            function canonical(raw,parent=""){
              if(typeof raw!=="string"||!raw||raw.length>512)failCode(5);
              if(packet.root&&raw.startsWith(packet.root))raw=raw.slice(packet.root.length);
              if(packet.mount){
                for(const base of [packet.mount+"/","/"+packet.mount+"/"]){
                  if(!raw.startsWith(base))continue;
                  raw=raw.slice(base.length);
                  if(raw.startsWith("__")||raw.startsWith("/")||raw.split("/").includes(".."))failCode(5);
                  break
                }
              }
              const roots=["plugin-private://","plugin://","__plugin__/","/__plugin__/",
                           "__plugins__/","/__plugins__/"];
              for(const scheme of roots){
                if(!raw.startsWith(scheme))continue;
                const prefix=scheme+provider+"/";
                if(!raw.startsWith(prefix)||raw.slice(prefix.length).split("/").includes(".."))failCode(5);
                raw=raw.slice(prefix.length);
                break
              }
              if(/[\\:%?#\u0000-\u001f]/.test(raw)||raw.startsWith("/"))failCode(5);
              const parts=raw.startsWith(".")?parent.split("/").slice(0,-1):[];
              for(const p of raw.split("/")){
                if(p===".")continue;
                if(p===".."){if(!parts.length)failCode(5);parts.pop()}
                else if(!p)failCode(5);else parts.push(p)
              }
              if(!parts.length||parts[0].startsWith("__"))failCode(5);
              return parts.join("/")
            }
            function define(name,deps,maybeFn){
              const fn=typeof deps==="function"?deps:maybeFn;
              const trimmed=typeof name==="string"?name.replace(/\/$/,""):"";
              if(moduleEntry!==undefined&&(trimmed==="__plugin__/"+provider||trimmed==="__plugins__/"+provider||
                 trimmed==="/__plugin__/"+provider||trimmed==="/__plugins__/"+provider)){
                if(providerRoot||typeof fn!=="function")failCode(6);
                providerRoot=fn;
                return
              }
              const path=canonical(name);
              if(path.endsWith(".json"))failCode(5);
              if(typeof fn!=="function"||registry.size>=8192||registry.has(path))failCode(5);
              if(moduleEntry!==undefined){
                if(path===entry)failCode(6);
                if(path===moduleEntry||path+".js"===moduleEntry){
                  const scopedName=trimmed.replace(/^\//,"");
                  if(scopedName!=="__plugin__/"+provider+"/"+path&&scopedName!=="__plugins__/"+provider+"/"+path)failCode(6);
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
                  pluginFactory||typeof fn!=="function")failCode(6);
              pluginFactory=fn
            }
            function load(id,parent=""){
              const base=canonical(id,parent);
              const key=[base,base+".js",base+".json",base+"/index.js"].find(k=>registry.has(k)||Object.hasOwn(sources,k));
              if(!key){
                if(typeof fallbackRequire==="function")return fallbackRequire(id);
                failCode(5)
              }
              if(cache.has(key))return cache.get(key).exports;
              const mod={id:key,exports:{},loaded:false};
              const local=name=>load(name,key);
              mod.require=local;cache.set(key,mod);
              try{
                if(key.endsWith(".json")){
                  if(!Object.hasOwn(sources,key))failCode(5);
                  mod.exports=JSON.parse(sources[key],(k,v)=>{
                    if(["constructor","prototype","__proto__"].includes(k))failCode(5);
                    return v
                  });
                  mod.loaded=true;return mod.exports
                }
                const fn=registry.get(key)||Function("scope",
                  "with(scope){return function(require,module,exports,define,definePlugin,requirePlugin,__filename,__dirname){\n"+
                  sources[key]+"\n}}")(scope);
                fn.call(mod.exports,local,mod,mod.exports,define,definePlugin,requirePlugin,key,key.split("/").slice(0,-1).join("/"));
                mod.loaded=true;return mod.exports
              }catch(e){cache.delete(key);throw e}
            }
            if(scope!==game){scope.define=define;scope.definePlugin=definePlugin;scope.require=load}
            let exported=load(entry);
            if(moduleEntry!==undefined&&!pluginFactory){
              if(!registeredMain||!registry.has(moduleEntry))failCode(6);
              if(!providerRoot)return load(registeredMain);
              let linked=false;
              const forward=name=>{
                const key=name===provider+"/"+moduleEntry?moduleEntry:canonical(name);
                if(key!==moduleEntry&&key+".js"!==moduleEntry)failCode(6);
                linked=true;return load(registeredMain)
              };
              const root={exports:{},require:forward};
              providerRoot.call(root.exports,forward,root,root.exports);
              if(!linked)failCode(6);
              return root.exports
            }
            if(pluginFactory){
              const mod={exports:{}};
              pluginFactory(define,load,mod,mod.exports,scope,scope.wx||wx,undefined,undefined,undefined,undefined,
                undefined,undefined,host.console,()=>failCode(4));
              exported=mod.exports
            }else if(registry.has(entry)&&typeof exported==="object"&&exported&&!Object.keys(exported).length){
              cache.delete(entry);exported=load(entry)
            }
            return exported
          }
          function launchGameContext(packet,index){
            try{
              const exported=evaluateInGameContext(packet);
              if(!exported||!["function","object"].includes(typeof exported)){codes[index]=7;return}
              modules.set(packet.alias,exported);
              gameContextAliases.add(packet.alias);
              codes[index]=10
            }catch(e){
              codes[index]=e?.__ltCode||(e instanceof SyntaxError?8:4)
            }
          }
          function isEnginePlugin(packet){
            return packet.alias==="UnityPlugin"||packet.provider==="wxe5a48f1ed5f544b7"||
              packet.provider==="wx70d8aa25ec591f7a"
          }
          function findEnginePlugin(alias){
            if(typeof alias!=="string"||!alias)return null;
            if(enginePlugins.has(alias))return enginePlugins.get(alias);
            const stripped=alias.replace(/^plugin:\/\//,"").replace(/\/+$/,"");
            for(const entry of enginePlugins.values()){
              if(entry.packet.alias===stripped||entry.packet.provider===stripped)return entry
            }
            return null
          }
          function registerEnginePlugin(packet,index){
            if(!Object.hasOwn(packet.sources,packet.entry)){codes[index]=5;return}
            enginePlugins.set(packet.alias,{packet,loaded:false,exported:null,pluginScope:null,pluginCustomEnv:null,
              customEnv:Object.assign(Object.create(null),{wx})});
            codes[index]=10
          }
          function loadEnginePlugin(alias,options){
            const entry=findEnginePlugin(alias);
            if(!entry||closed)denied();
            const blockedEnvKeys=["__proto__","constructor","prototype","define","definePlugin","requirePlugin",
              "requireHostModule","GameGlobal","window","global","self","globalThis","wx","customEnv","pluginEnv"];
            if(options&&options.customEnv&&typeof options.customEnv==="object"){
              for(const key of Object.keys(options.customEnv)){
                if(["__proto__","constructor","prototype"].includes(key))continue;
                entry.customEnv[key]=options.customEnv[key];
                if(entry.pluginCustomEnv&&key!=="wx")entry.pluginCustomEnv[key]=options.customEnv[key];
                if(entry.pluginScope&&!blockedEnvKeys.includes(key))entry.pluginScope[key]=options.customEnv[key]
              }
            }
            if(entry.loaded)return entry.exported;
            try{
              const pluginScope=Object.create(game);
              const activeWx=entry.customEnv.wx||wx;
              const pluginWx=Object.create(activeWx);
              pluginWx.getAccountInfoSync=()=>({
                ...(typeof activeWx.getAccountInfoSync==="function"?activeWx.getAccountInfoSync():{}),
                plugin:{appId:entry.packet.provider,version:entry.packet.version||""}
              });
              const pluginCustomEnv=Object.assign(Object.create(null),entry.customEnv,{wx:pluginWx});
              for(const key of Object.keys(entry.customEnv)){
                if(!blockedEnvKeys.includes(key))pluginScope[key]=entry.customEnv[key]
              }
              Object.assign(pluginScope,{
                GameGlobal:pluginScope,window:pluginScope,global:pluginScope,self:pluginScope,globalThis:pluginScope,
                wx:pluginWx,customEnv:pluginCustomEnv,
                pluginEnv:{platform:info.device?.platform||"ios",customEnv:pluginCustomEnv,wx:pluginWx},
                requireHostModule(name){
                  if(typeof name==="string"&&Object.hasOwn(pluginCustomEnv,name))return pluginCustomEnv[name];
                  if(typeof hostRequire==="function")return hostRequire(name);
                  throw new Error("Host module not found")
                }
              });
              entry.pluginScope=pluginScope;entry.pluginCustomEnv=pluginCustomEnv;
              const exported=evaluateInGameContext(entry.packet,pluginScope,options&&options.enableRequireHostModule?hostRequire:null);
              if(exported==null||!["function","object"].includes(typeof exported)){
                const e=new Error("Game plugin unavailable");e.__ltCode=7;throw e
              }
              entry.exported=exported;entry.loaded=true;
              return exported
            }catch(e){
              const code=e?.__ltCode||(e instanceof SyntaxError?8:e instanceof ReferenceError?9:e instanceof TypeError?10:4);
              const detail=String((e?.name||"Error")+": "+(e?.message||""));
              if(typeof onPluginError==="function")onPluginError(code,detail);
              denied()
            }
          }
          function requirePlugin(alias,options,fail){
            if(!closed&&findEnginePlugin(alias)){
              if(typeof options==="function"||typeof fail==="function"){
                queueMicrotask(()=>{
                  if(closed)return;
                  try{
                    const mod=loadEnginePlugin(alias,null);
                    if(typeof options==="function")options(mod)
                  }catch(_){
                    if(typeof fail==="function")fail({errMsg:"requirePlugin:fail unavailable"})
                  }
                });
                return
              }
              return loadEnginePlugin(alias,options)
            }
            if(!closed&&typeof alias==="string"&&gameContextAliases.has(alias)){
              if(typeof options==="function"||typeof fail==="function"){
                queueMicrotask(()=>{
                  if(closed)return;
                  if(typeof options==="function")options(modules.get(alias))
                });
                return
              }
              return modules.get(alias)
            }
            if(typeof options==="function"||typeof fail==="function"){
              queueMicrotask(()=>{
                if(closed)return;
                if(modules.has(alias)){if(typeof options==="function")options(modules.get(alias))}
                else if(typeof fail==="function")fail({errMsg:"requirePlugin:fail unavailable"})
              });
              return
            }
            if(closed||typeof alias!=="string"||!modules.has(alias))denied();
            // The page opts in and supplies plain public data by name. Never
            // transfer its module registry, JS functions or its privileged wx.
            if(options!=null){
              if(typeof options!=="object")denied();
              const env=options.customEnv,values=Object.create(null);
              if(env!=null){
                if(typeof env!=="object"||Array.isArray(env)||Object.keys(env).length>16)denied();
                for(const name of Object.keys(env)){
                  if(name==="wx"){if(env[name]!==wx)denied();continue}
                  if(options.enableRequireHostModule!==true||!/^[A-Za-z_$][A-Za-z0-9_$]{0,95}$/.test(name)||
                    ["__proto__","constructor","prototype","then","caller","callee","arguments"].includes(name)||
                    !validMessage(env[name]))denied();
                  values[name]=env[name]
                }
              }
              if(options.enableRequireHostModule===true){
                if(!validMessage(values))denied();
                const channel=bindingsByName.get(alias);
                if(channel&&!channel.bound){channel.bound=true;channel.send({op:"bind",values})}
              }
            }
            return modules.get(alias)
          }
          requirePlugin.async=async(alias,options)=>requirePlugin(alias,options);
          return {
            boot(requireFn){
              hostRequire=requireFn||null;
              return Promise.all(packets.map((packet,index)=>
                isEnginePlugin(packet)
                  ? Promise.resolve(registerEnginePlugin(packet,index))
                  : packet.context==="gameContext"
                    ? Promise.resolve(launchGameContext(packet,index))
                    : launch(packet,index)
              )).then(()=>codes)
            },
            requirePlugin,
            workerInfo:()=>environment,
            update(message){
              if(message.op==="network"){
                const value=networkState(message.value);
                for(const channel of channels)if(channel.compiled)channel.send({op:"network",value});
                return
              }
              if(message.op==="visibility")environment.hidden=message.hidden;
              if(message.op==="size"){
                Object.assign(environment.window,message.value);Object.assign(environment.system,message.value)
              }
              for(const channel of channels)channel.send(message)
            },
            close(){closed=true;for(const channel of channels)channel.stop();modules.clear();enginePlugins.clear();gameContextAliases.clear()}
          }
        }
        """#
}
#endif
