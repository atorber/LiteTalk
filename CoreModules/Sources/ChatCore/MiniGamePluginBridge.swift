#if canImport(WebKit) && canImport(SwiftUI)
/// Owns the page end of each isolated plugin. Construction and manager getters
/// return local handles so that a listener can be registered in the same turn.
/// Only a worker reply can deliver data, events or a canvas. Never synthesize
/// service results when a dependency is absent or an isolated call fails.
enum MiniGamePluginBridge {
    static let source = #"""
        \#(MiniGamePluginWorker.source)
        function gamePlugins(host,wx,info,packets,unavailable){
          const modules=new Map(),channels=new Set(),bindingsByName=new Map(),codes=packets.map(()=>1);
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
              function exportsOf(message){
                const wrap=key=>function(...args){
                  const action={op:"root",key,args:encode(args,0,key),construct:!!new.target};
                  return new.target||key===""||key==="default"?reference(action):request(action)
                };
                const out=message.keys.includes("")?wrap(""):Object.create(null);
                for(const key of message.keys)if(key)out[key]=wrap(key);
                for(const [key,value] of Object.entries(message.constants))out[key]=value;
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
                if(message.op==="fault"){stop();return}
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
          function requirePlugin(alias,options,fail){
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
            ready:Promise.all(packets.map(launch)).then(()=>codes),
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
            close(){closed=true;for(const channel of channels)channel.stop();modules.clear()}
          }
        }
        """#
}
#endif
