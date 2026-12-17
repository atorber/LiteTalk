#if canImport(SwiftUI) && canImport(WebKit)
/// Browser-side adapter for the standard Mini Game interfaces. Only the package
/// reader supplies code; package scripts are passed as arguments, never HTML.
/// WebKit's sandbox/CSP and the host allowlist, not the JS namespace, enforce access.
@MainActor
enum MiniGameBootstrap {
    static let source = #"""
        (function(host){
          "use strict";
          \#(MiniGamePluginBridge.source)
          \#(MiniGameWorkerSource.check)
          \#(MiniGameWorkerSource.timerScope)
          let begun=false,status=0,painted=false;
          // Counters only: never expose paths, URLs, JS messages, user data or pixels.
          const progress={modules:0,canvases:0,context:0,draws:0,scheduled:0,ticks:0,wakeups:0,
            images:0,loaded:0,imageErrors:0,networkErrors:0,errors:0,pluginMisses:0,pluginError:0};
          const failures=new WeakMap();
          function unavailable(code){
            if(code===-3&&!painted)progress.pluginMisses++;
            const error=new Error("Mini Game facility unavailable");
            failures.set(error,code);throw error
          }
          function fail(e){
            const code=failures.get(e) || (e instanceof SyntaxError?-5:e instanceof TypeError?-6:-1);
            if(!painted)status=code;
            return code
          }
          Object.defineProperty(host,"__ltGameStatus",{value:()=>status});
          Object.defineProperty(host,"__ltStartGame",{value:async function(scripts,info,saved,packets=[]){
            if(begun)return [-1];
            begun=true;
            const wx=Object.create(null), game={};
            const doc=host.document,clock=host.performance;
            const diagMessages=[];
            const diagFs=new Set(["readFile","readCompressedFile","writeFile","unzip","readZipEntry","saveFile"]);
            function hostOf(u){try{return new URL(String(u)).host||"?"}catch(_){return "?"}}
            function pushDiag(prefix,err){
              if(diagMessages.length>=16)return;
              const raw=err&&typeof err==="object"?((err.name||"Error")+": "+(err.message||"")):String(err??"");
              const sanitized=raw
                .replace(/https?:\/\/([^\/\s:?#]+)\S*/gi,"<$1>")
                .replace(/(?:wxapp|wxfile|blob|data):\/\/\S+/gi,"<url>")
                .replace(/(?:\/[A-Za-z0-9._-]+){2,}/g,"<path>")
                .replace(/\s+/g," ").trim().slice(0,140);
              const line="["+prefix+"] "+(sanitized||"unknown");
              if(diagMessages.includes(line))return;
              diagMessages.push(line);
              try{host.webkit.messageHandlers.invokeHandler.postMessage({event:"ltGameDiag",paramsString:JSON.stringify({message:line}),callbackId:0})}catch(_){}
            }
            Object.defineProperty(host,"__ltGameDiag",{value:()=>diagMessages.slice()});
            const invokeHandler=host.webkit.messageHandlers.invokeHandler;
            const callbacks=new Map(),events=new Map(),tasks=new Map(),frames=new Map(),audios=new Set();
            const has=(o,k)=>Object.prototype.hasOwnProperty.call(o,k);
            const copy=v=>JSON.parse(JSON.stringify(v));
            let counter=0,screen=null,hidden=!!info.hidden,currentSocket=null,stopped=false;
            const gameTimers=installGameTimers(game,hidden);
            // WAGame supplies both names on system info. Some older adapters
            // copy devicePixelRatio back onto GameGlobal and use it to size
            // their 2D textures; undefined turns the backing sizes into zero.
            const density=[info.window.pixelRatio,info.system.pixelRatio,info.system.devicePixelRatio,host.devicePixelRatio]
              .find(value=>Number.isFinite(value)&&value>0)??1;
            info.window.pixelRatio=density;
            info.system.pixelRatio=info.system.devicePixelRatio=density;
            const resources=info.resources||[];
            delete info.resources;
            const isIOS=info.device?.platform==="ios";
            const bufferURLs=new Map();
            let bufferBytes=0;
            const dependencies=gamePlugins(host,wx,info,packets,unavailable,game,
              (code,detail)=>{
                if(!painted&&!progress.pluginError)progress.pluginError=code;
                if(detail)pushDiag("plugin",detail);
              });
            function stop(){
              if(stopped)return;
              stopped=true;gameTimers.close();userButtons.clear();closeInteractions();dependencies.close();cancelPackageLoads();
              for(const url of bufferURLs.keys()){try{host.URL.revokeObjectURL(url)}catch(_){}}
              bufferURLs.clear();bufferBytes=0;
              for(const context of contexts)context.stop();
              interruptedWorker=null;
              for(const id of frames.keys())cancelFrame(id);
              for(const audio of audios)audio.pause();
              callbacks.clear();events.clear();tasks.clear()
            }
            Object.defineProperty(host,"__ltStopGame",{value:stop});
            host.addEventListener("pagehide",stop,{once:true});
            const add=(set,fn)=>{if(typeof fn==="function")set.add(fn)};
            const remove=(set,fn)=>{if(fn==null)set.clear();else set.delete(fn)};
            function send(set,value){
              if(set)for(const fn of Array.from(set)){
                try{fn(value)}catch(e){if(set!==events.get("Error"))report(e)}
              }
            }
            const fire=(name,data)=>send(events.get(name),data);
            function report(e){
              if(!painted)progress.errors++;
              if(e)pushDiag("async",e);
              fire("Error",{message:"Mini Game runtime error",stack:""})
            }
            for(const name of ["Show","Hide","AppShow","AppHide","Error","WindowResize","DeviceOrientationChange",
                "TouchStart","TouchMove","TouchEnd","TouchCancel","AudioInterruptionBegin","AudioInterruptionEnd",
                "MemoryWarning","NetworkStatusChange","SocketOpen","SocketClose","SocketError","SocketMessage",
                "KeyboardInput","KeyboardComplete","KeyboardConfirm","KeyboardHeightChange","ShareAppMessage",
                "ShareTimeline","PageNotFound","UnhandledRejection","NeedPrivacyAuthorization","GyroscopeChange",
                "DeviceMotionChange","BLECharacteristicValueChange","AddToFavorites","CopyUrl","Handoff",
                "GameLiveStateChange"]){
              const listeners=new Set();events.set(name,listeners);
              wx["on"+name]=fn=>add(listeners,fn);
              wx["off"+name]=fn=>remove(listeners,fn)
            }
            const binary=raw=>{
              if(!raw||!Array.isArray(raw.__nativeBuffers__))return raw;
              for(const blob of raw.__nativeBuffers__){
                if(!["data","arrayBuffer"].includes(blob.key)||typeof blob.base64!=="string")continue;
                const text=host.atob(blob.base64),a=new Uint8Array(text.length);
                for(let i=0;i<a.length;i++)a[i]=text.charCodeAt(i);
                raw[blob.key]=a.buffer
              }
              delete raw.__nativeBuffers__;return raw
            };
            function invoke(event,args,reply){
              const id=++counter;
              if(callbacks.size>=512){queueMicrotask(()=>reply({errMsg:event+":fail busy"}));return}
              callbacks.set(id,reply);
              try{
                let body=args||{};
                if(body.data instanceof ArrayBuffer||ArrayBuffer.isView(body.data)){
                  let data=body.data,bytes=data instanceof ArrayBuffer?new Uint8Array(data):
                    new Uint8Array(data.buffer,data.byteOffset,data.byteLength);
                  if(bytes.byteLength>33554432)throw new Error();
                  let text="";
                  for(let i=0;i<bytes.length;i+=8192)text+=String.fromCharCode(...bytes.subarray(i,i+8192));
                  body={...body,data:undefined,__nativeBuffers__:[{key:"data",base64:host.btoa(text)}]}
                }
                const paramsString=JSON.stringify(body);
                if(paramsString.length>50331648)throw new Error();
                invokeHandler.postMessage({event,paramsString,callbackId:id});return id
              }catch(_){
                callbacks.delete(id);queueMicrotask(()=>reply({errMsg:event+":fail invalid arguments"}))
              }
            }
            function complete(o,ok,result){
              const fn=ok?o?.success:o?.fail;
              try{if(typeof fn==="function")fn(result)}
              finally{if(typeof o?.complete==="function")o.complete(result)}
            }
            const success=(name,o,r={})=>complete(o,true,{...r,errMsg:name+":ok"});
            const reject=(name,o,reason="unavailable")=>complete(o,false,{errMsg:name+":fail "+reason});
            function request(name,o={},args=o){
              function run(callbacks){
                invoke(name,args,r=>{
                  if(r?.errMsg===name+":ok"){
                    if((name==="getSetting"||name==="openSetting")&&Array.isArray(r.authSetting)){
                      const settings=Object.create(null);
                      for(const item of r.authSetting){
                        if(typeof item?.scope==="string"&&[1,2].includes(item.state))
                          settings[item.scope]=item.state===1
                      }
                      r={...r,authSetting:settings}
                    }
                    success(name,callbacks,r)
                  }else{
                    const why=String(r?.errMsg||"unavailable").replace(/^.*?:fail\s*/,"");
                    if(diagFs.has(name))pushDiag("fs",name+": "+why);
                    reject(name,callbacks,why)
                  }
                })
              }
              return callbacksOrPromise(o,run)
            }
            function callbacksOrPromise(o,run){
              if(["success","fail","complete"].some(k=>typeof o?.[k]==="function"))return run(o);
              const promise=new Promise((success,fail)=>run({success,fail}));
              promise.catch(()=>{});return promise
            }
            Object.defineProperty(host,"WeixinJSBridge",{value:{
              invokeCallbackHandler(id,result){
                const cb=callbacks.get(id);callbacks.delete(id);
                if(!cb)return false;
                cb(binary(result));return true
              },
              subscribeHandler(event,value){
                if(stopped)return;
                if(event==="onLtCloudRevoked")cloudFeatures.clear();
                if(cloudEvents.has(event))return cloudEvents.get(event)(value);
                if(event==="onGameUserButton")return buttonTap(value);
                if(event==="onShareAppMessage")return void menuShare();
                if(event.startsWith("onKeyboard"))return keyboardEvent(event,value);
                if(event==="onAppEnterBackground")return saveBeforeHide();
                if(event==="onAppEnterForeground")return visibility(false,value);
                if(event==="onViewDidResize")return resize(value);
                if(event==="onMemoryWarningReceive")return fire("MemoryWarning",value);
                if(event==="onNetworkStatusChange"||event==="onLtGameNetworkSnapshot"){
                  if(!hidden)dependencies.update({op:"network",value});
                  if(event==="onNetworkStatusChange")fire("NetworkStatusChange",value);
                  return
                }
                if(event==="onUpdateStatusChange"){
                  if(value.state==="updating"||value.state==="noUpdate")fire("CheckForUpdate",{hasUpdate:value.state==="updating"});
                  if(value.state==="updateReady")fire("UpdateReady",value);
                  if(value.state==="updateFailed")fire("UpdateFailed",value);
                  return
                }
                const key=Object.keys(value||{}).find(k=>k.endsWith("TaskId"));
                if(key)tasks.get(String(value[key]))?.event(binary(value))
              }
            }});
            wx.env={USER_DATA_PATH:"wxfile://usr"};
            wx.getPerformance=()=>({
              now:()=>clock.now(),
              timeOrigin:clock.timeOrigin||0,
              createObserver:()=>({observe(){},disconnect(){}})
            });
            wx.getLaunchOptionsSync=()=>copy(info.launch);
            let entered=info.launch;
            wx.getEnterOptionsSync=()=>copy(entered);
            for(const [name,key] of Object.entries({getSystemInfoSync:"system",getMenuButtonBoundingClientRect:"menu",
              getDeviceInfo:"device",getWindowInfo:"window",getAccountInfoSync:"account",getAppBaseInfo:"app",
              getSystemSetting:"systemSetting",getAppAuthorizeSetting:"appAuthorizeSetting",getBatteryInfoSync:"battery"}))
              wx[name]=()=>copy(info[key]);
            wx.getSystemInfo=o=>queueMicrotask(()=>success("getSystemInfo",o,wx.getSystemInfoSync()));
            wx.getSystemInfoAsync=o=>callbacksOrPromise(o,cb=>queueMicrotask(()=>success("getSystemInfoAsync",cb,wx.getSystemInfoSync())));
            wx.getRendererUserAgent=()=>Promise.resolve((host.navigator&&host.navigator.userAgent)||"MicroMessenger/8.0.81");
            wx.isHighPerformanceMode=()=>isIOS;
            wx.updateWeChatApp=o=>callbacksOrPromise(o,cb=>queueMicrotask(()=>success("updateWeChatApp",cb)));
            wx.createBufferURL=buffer=>{
              if(stopped||typeof host.URL?.createObjectURL!=="function"||typeof host.Blob!=="function")return "";
              let view;
              if(buffer instanceof ArrayBuffer)view=new Uint8Array(buffer);
              else if(ArrayBuffer.isView(buffer))view=new Uint8Array(buffer.buffer,buffer.byteOffset,buffer.byteLength);
              else return "";
              const size=view.byteLength;
              if(bufferURLs.size>=128||bufferBytes+size>64*1024*1024)return "";
              const url=host.URL.createObjectURL(new host.Blob([view]));
              bufferURLs.set(url,size);bufferBytes+=size;
              return url
            };
            wx.revokeBufferURL=url=>{
              if(typeof url!=="string"||!bufferURLs.has(url))return false;
              const size=bufferURLs.get(url)||0;
              bufferURLs.delete(url);bufferBytes=Math.max(0,bufferBytes-size);
              try{host.URL.revokeObjectURL(url)}catch(_){}
              return true
            };
            wx.createWebAudioContext=()=>{
              const Ctor=host.AudioContext||host.webkitAudioContext;
              return Ctor?new Ctor():undefined
            };
            wx.createImageData=(a,b,c)=>{
              if(typeof host.ImageData!=="function")return undefined;
              return c!==undefined?new host.ImageData(a,b,c):new host.ImageData(a,b)
            };
            wx.getBatteryInfo=o=>callbacksOrPromise(o,cb=>queueMicrotask(()=>success("getBatteryInfo",cb,wx.getBatteryInfoSync())));
            wx.getDeviceBenchmarkInfo=o=>callbacksOrPromise(o,cb=>queueMicrotask(()=>success("getDeviceBenchmarkInfo",cb,{benchmarkLevel:50,modelLevel:1})));
            wx.getExptInfoSync=()=>({});
            for(const name of ["login","authorize","getSetting","openSetting","getNetworkType","getPrivacySetting",
              "requirePrivacyAuthorize","showModal","showActionSheet","showToast","hideToast","showLoading","hideLoading",
              "setKeepScreenOn","vibrateShort","vibrateLong","exitMiniProgram","saveFile","getFileInfo","getSavedFileList","removeSavedFile"])
              wx[name]=o=>request(name,o);
            // Synchronous capability probes read getGameLiveState().isLive.
            // Do not advertise that getter until there is a real live service.
            const blocked=new Set(["getUserInfo","getShareInfo","getGroupEnterInfo","openUrl",
              "getChatToolInfo","openChatTool","exitChatTool","shareAppMessageToGroup","shareInvitationToLiveRoom"]);
            for(const name of ["setUserCloudStorage","removeUserCloudStorage","modifyFriendInteractiveStorage",
                "requestMidasPayment","requestVirtualPayment","startSoterAuthentication"])blocked.add(name);
            for(const name of blocked)wx[name]=o=>failure(name,o);
            // A factory can be called during bootstrap without canIUse. Give
            // callers the error surface, never a load, reward or close event.
            (()=>{
              \#(MiniProgramServiceRuntime.unavailableAdFactory)
              for(const key of ["createRewardedVideoAd","createInterstitialAd","createBannerAd","createCustomAd"]){
                blocked.add(key);wx[key]=create
              }
            })();
            \#(MiniProgramCloudAPI.gameSource)
            \#(MiniGameInteractions.source)
            \#(MiniGameUserButton.source)
            const nativeWasm=host.WebAssembly;
            function resolveWasmURL(source){
              if(typeof source!=="string"||!source||source.length>1024||/[\\\0?#]/.test(source))throw new Error("WXWebAssembly: invalid module path");
              if(source.startsWith("wxfile://")){
                const url=new URL(source);
                if(url.protocol!=="wxfile:"||url.username||url.password||url.pathname.split("/").includes(".."))throw new Error("WXWebAssembly: invalid module path");
                return url.href;
              }
              if(source.includes(":"))throw new Error("WXWebAssembly: invalid module path");
              const trimmed=source.replace(/^\.?\//,"");
              const parts=trimmed.split("/");
              if(!parts.length||parts.some(p=>!p||p===".."||p.startsWith("__")))throw new Error("WXWebAssembly: invalid module path");
              const url=new URL(trimmed,doc.baseURI);
              if(url.protocol!=="wxapp:"||url.origin!==new URL(doc.baseURI).origin)throw new Error("WXWebAssembly: invalid module path");
              return url.href;
            }
            async function fetchWasmBytes(source){
              const url=resolveWasmURL(source);
              const res=await host.fetch(url,{headers:{Accept:"application/wasm"}});
              if(!res.ok)throw new Error("WXWebAssembly: failed to load module");
              return await res.arrayBuffer();
            }
            const wasmFail=e=>{pushDiag("wasm",e);throw e};
            const wxWasm=nativeWasm?Object.freeze({
              instantiate(source,imports={}){
                if(typeof source==="string")return fetchWasmBytes(source).then(buf=>nativeWasm.instantiate(buf,imports)).catch(wasmFail);
                return nativeWasm.instantiate(source,imports).catch(wasmFail);
              },
              compile(source){
                if(typeof source==="string")return fetchWasmBytes(source).then(buf=>nativeWasm.compile(buf)).catch(wasmFail);
                return nativeWasm.compile(source).catch(wasmFail);
              },
              validate:nativeWasm.validate,Module:nativeWasm.Module,Instance:nativeWasm.Instance,
              Memory:nativeWasm.Memory,Table:nativeWasm.Table,Global:nativeWasm.Global,
              CompileError:nativeWasm.CompileError,LinkError:nativeWasm.LinkError,RuntimeError:nativeWasm.RuntimeError
            }):undefined;
            wx.canIUse=name=>{
              if(typeof name!=="string"||!name)return false;
              if(cloudFeatures.has(name))return true;
              if(name.startsWith("cloud."))return false;
              if((name==="WXWebAssembly"||name.startsWith("WXWebAssembly."))&&wxWasm)return true;
              const root=name.split(".")[0];
              return !blocked.has(root)&&typeof wx[root]==="function"&&
                !["reportEvent","reportPerformance","reportMonitor","reportScene","getABTestConfig",
                  "triggerGC","getRealtimeLogManager","getLogManager"].includes(root);
            };
            wx.isChatTool=()=>false;
            wx.triggerGC=()=>{};
            wx.reportUserBehaviorBranchAnalytics=()=>{};
            const logger={log(){},debug(){},info(){},warn(){},error(){},setFilterMsg(){},addFilterMsg(){},in(){},tag(){return logger}};
            wx.getRealtimeLogManager=()=>logger;
            wx.getLogManager=()=>logger;
            wx.reportEvent=()=>{};
            wx.reportPerformance=()=>{};
            wx.reportMonitor=()=>{};
            wx.reportScene=()=>{};
            wx.getABTestConfig=()=>({});
            wx.setEnableDebug=(o={})=>callbacksOrPromise(o,cb=>queueMicrotask(()=>success("setEnableDebug",cb)));
            const updates={};
            for(const name of ["CheckForUpdate","UpdateReady","UpdateFailed"]){
              const set=new Set();events.set(name,set);
              updates["on"+name]=fn=>add(set,fn);
              updates["off"+name]=fn=>remove(set,fn)
            }
            updates.applyUpdate=()=>request("applyUpdate",{});
            wx.getUpdateManager=()=>updates;
            const fs=Object.create(null);
            for(const name of ["readFile","writeFile","appendFile","unlink","mkdir","rmdir","readdir","access","copyFile",
              "saveFile","getSavedFileList","getSavedFileInfo","removeSavedFile","getFileInfo","rename","truncate",
              "open","close","write","ftruncate","readCompressedFile","unzip","readZipEntry"])fs[name]=o=>request(name,o);
            \#(MiniGameFiles.source)
            wx.getFileSystemManager=()=>fs;

            const storage=new Map(Object.entries(saved));
            function stored(key){
              const v=storage.get(String(key)); if(!v)return "";
              if(String(v.dataType).toLowerCase()==="string")return v.data;
              try{return JSON.parse(v.data)}catch(_){return v.data}
            }
            const sizeOf=text=>new TextEncoder().encode(text).length;
            const storageBytes=()=>Array.from(storage).reduce((n,[k,v])=>n+sizeOf(k)+sizeOf(v.data),0);
            \#(MiniGameStorage.source)
            wx.getStorageSync=stored;
            wx.getStorageInfoSync=()=>({keys:Array.from(storage.keys()),currentSize:Math.ceil(storageBytes()/1024),limitSize:10240});
            wx.setStorageSync=(key,v)=>change("setStorage",key,v);
            wx.removeStorageSync=key=>change("removeStorage",key);
            wx.clearStorageSync=()=>change("clearStorage");
            wx.getStorage=(o={})=>callbacksOrPromise(o,cb=>queueMicrotask(()=>storage.has(o.key)?
              success("getStorage",cb,{data:stored(o.key)}):reject("getStorage",cb,"not found")));
            wx.getStorageInfo=(o={})=>callbacksOrPromise(o,cb=>queueMicrotask(()=>success("getStorageInfo",cb,wx.getStorageInfoSync())));
            for(const name of ["setStorage","removeStorage","clearStorage"])
              wx[name]=(o={})=>callbacksOrPromise(o,cb=>change(name,o.key,o.data,cb));

            // Game network tasks use native domain checks and the existing per-page task owner.
            function network(type,name,o={}){
              const socket=type==="Socket",key=type.toLowerCase()+"TaskId",id="game"+(++counter);
              const task={},listeners=new Map();
              let ended=false,started=false,wantsAbort=false;
              const args={};
              for(const k of ["url","header","method","timeout","data","responseType","name","formData","filePath","protocols","enableChunked","redirect"])
                if(has(o,k))args[k]=o[k];
              args[key]=id;
              for(const what of ["HeadersReceived","ProgressUpdate","Open","Close","Message","Error","ChunkReceived"]){
                const set=new Set();listeners.set(what,set);
                task["on"+what]=fn=>add(set,fn);
                task["off"+what]=fn=>remove(set,fn)
              }
              const operation=(op,options={})=>{
                if(ended){reject(op,options,"task closed");return}
                const action="operate"+type+"Task";
                invoke(action,{[key]:id,operationType:op,code:options.code,reason:options.reason,data:options.data},r=>{
                  if(r.errMsg===action+":ok")success(op,options);else reject(op,options)
                })
              };
              if(socket){
                task.send=opt=>operation("send",opt);
                task.close=opt=>operation("close",opt);
                currentSocket=task
              }else task.abort=()=>{if(!ended&&!wantsAbort){wantsAbort=true;if(started)operation("abort")}};
              const finish=()=>{ended=true;tasks.delete(id);if(task===currentSocket)currentSocket=null};
              function notify(what,result){
                send(listeners.get(what),result);
                if(socket&&currentSocket===task)fire("Socket"+what,result)
              }
              tasks.set(id,{event:r=>{
                if(ended)return;
                if(r.state==="headersReceived")return notify("HeadersReceived",r);
                if(r.state==="progressUpdate")return notify("ProgressUpdate",r);
                if(r.state==="chunked")return notify("ChunkReceived",{data:r.data});
                if(socket){
                  const what=({open:"Open",close:"Close",message:"Message",fail:"Error",error:"Error"})[r.state];
                  if(what)notify(what,r);
                  if(what==="Error"&&!painted)progress.networkErrors++;
                  if(what==="Close"||what==="Error")finish();
                  return
                }
                if(r.state==="success"){
                  finish();
                  if(Number.isInteger(r.statusCode)&&r.statusCode>=400)pushDiag("net",name+" status="+r.statusCode+" host="+hostOf(o.url));
                  if(type==="Request"&&typeof r.data==="string"&&(o.dataType??"json")==="json"){
                    try{r.data=JSON.parse(r.data)}catch(_){}
                  }
                  success(name,o,r)
                }else if(r.state==="fail"){
                  if(!painted&&!wantsAbort)progress.networkErrors++;
                  const why=wantsAbort?"abort":String(r.errMsg||"request failed").split(":fail ").pop();
                  if(!wantsAbort)pushDiag("net",name+" fail host="+hostOf(o.url)+": "+why);
                  finish();reject(name,o,why)
                }
              }});
              const create="create"+type+"Task";
              invoke(create,args,r=>{
                if(ended)return;
                if(r.errMsg!==create+":ok"||String(r[key])!==id){
                  if(!painted&&!wantsAbort)progress.networkErrors++;
                  const why=String(r.errMsg||"task unavailable").split(":fail ").pop();
                  pushDiag("net",name+" create fail host="+hostOf(o.url)+": "+why);
                  if(socket)notify("Error",r);
                  finish();reject(name,o,why);return
                }
                started=true;
                if(wantsAbort)operation("abort");
                if(socket)success(name,o)
              });
              return task
            }
            for(const [name,type] of Object.entries({request:"Request",downloadFile:"Download",uploadFile:"Upload",connectSocket:"Socket"}))
              wx[name]=o=>network(type,name,o);
            wx.sendSocketMessage=o=>currentSocket?currentSocket.send(o):reject("sendSocketMessage",o);
            wx.closeSocket=o=>currentSocket?currentSocket.close(o):reject("closeSocket",o);
            // This game starts its gyroscope bridge unconditionally and ignores
            // the failure callback. Keep the optional sensor surface safe.
            wx.startGyroscope=o=>failure("startGyroscope",o);
            wx.stopGyroscope=o=>failure("stopGyroscope",o);

            let fps=60;
            function unschedule(entry){
              if(entry.request!=null)host.cancelAnimationFrame(entry.request);
              if(entry.timer!=null)host.clearTimeout(entry.timer);
              entry.timer=entry.request=null;
              entry.tick=null
            }
            function schedule(id,entry){
              if(stopped||hidden||!frames.has(id))return;
              // An attached WKWebView can withhold rAF until the launch overlay
              // leaves. Use a one-shot wake-up only while waiting for first
              // paint. This never counts as a frame without an actual draw.
              const tick=(time,fallback=false)=>{
                if(stopped||hidden||entry.tick!==tick||!frames.has(id))return;
                unschedule(entry);
                if(fps<60&&time-entry.start+1<1000/fps){schedule(id,entry);return}
                frames.delete(id);
                if(!painted){progress.ticks++;if(fallback)progress.wakeups++}
                try{entry.fn(time)}catch(e){fail(e);report(e)}
              };
              entry.tick=tick;
              entry.request=host.requestAnimationFrame(tick);
              if(!painted)entry.timer=host.setTimeout(()=>{
                if(!painted)tick(clock.now(),true)
              },Math.max(100,1000/fps))
            }
            function frame(fn){
              if(typeof fn!=="function")throw new TypeError();
              const id=++counter,entry={fn,start:clock.now(),request:null};
              if(!painted)progress.scheduled++;
              frames.set(id,entry);schedule(id,entry);return id
            }
            function cancelFrame(id){
              const entry=frames.get(id);
              if(entry){unschedule(entry);frames.delete(id)}
            }
            wx.setPreferredFramesPerSecond=n=>{if(Number.isFinite(n)&&n>=1&&n<=120)fps=n};
            let resume=[];
            function visibility(hide,value){
              if(hide===hidden)return;
              hidden=hide;
              gameTimers.visibility(hidden);
              if(hide){suspendInteractions();cancelPackageLoads()}
              dependencies.update({op:"visibility",hidden});
              for(const context of contexts)context.update({op:"visibility",hidden});
              if(hide){
                for(const item of frames.values())unschedule(item);
                resume=Array.from(audios).filter(a=>!a.paused);
                for(const a of resume)a.pause();
                fire("Hide",{});fire("AudioInterruptionBegin",{})
              }else{
                entered={...info.launch,...value};
                fire("Show",copy(entered));deliverWorkerLoss();fire("AudioInterruptionEnd",{});
                for(const a of resume)if(audios.has(a))a.play().catch(()=>{});
                resume=[];
                for(const [id,item] of frames)if(item.request==null)schedule(id,item)
              }
            }
            function resize(value){
              const size=value?.size||value||{};
              const windowWidth=size.windowWidth||size.width||host.innerWidth;
              const windowHeight=size.windowHeight||size.height||host.innerHeight;
              if(!(windowWidth>0&&windowHeight>0))return;
              Object.assign(info.window,{windowWidth,windowHeight});
              Object.assign(info.system,{windowWidth,windowHeight});
              game.innerWidth=windowWidth;game.innerHeight=windowHeight;
              dependencies.update({op:"size",value:{windowWidth,windowHeight}});
              for(const context of contexts)context.update({op:"size",value:{windowWidth,windowHeight}});
              fire("WindowResize",{windowWidth,windowHeight})
            }

            // Some game adapters replace a canvas's prototype with a virtual
            // HTMLElement. Use real WebKit getters, not the resulting JS
            // expandos, for DOM membership, backing size and input geometry.
            const nativeCanvas=host.HTMLCanvasElement.prototype;
            const width=Object.getOwnPropertyDescriptor(nativeCanvas,"width");
            const height=Object.getOwnPropertyDescriptor(nativeCanvas,"height");
            const contains=host.Node.prototype.contains.bind(doc);
            const bounds=host.Element.prototype.getBoundingClientRect;
            let screenContext=null,screenLost=false,repainting=false,losses=0;
            let unwatch=null;
            function reportSurface(){
              try{invokeHandler.postMessage({event:"ltGameSurfaceChanged",paramsString:"{}",callbackId:0})}catch(_){}
            }
            // Only the primary canvas can interrupt the displayed game.
            // Install before adapters replace its prototype or add listeners.
            // Never manufacture a restore event or call an app's GL extension.
            function trackSurface(canvas){
              const listen=host.EventTarget.prototype.addEventListener.bind(canvas);
              function lost(event){
                const context=screenContext,gl=event.type==="webglcontextlost";
                if(stopped||!event.isTrusted||!context||gl!==(typeof context.drawArrays==="function"))return;
                if(typeof context.isContextLost==="function"&&!context.isContextLost())return;
                if(gl&&event.cancelable)event.preventDefault();
                if(screenLost)return;
                screenLost=true;repainting=true;losses++;
                painted=false;status=0;
                reportSurface()
              }
              function restored(event){
                const context=screenContext,gl=event.type==="webglcontextrestored";
                if(stopped||!event.isTrusted||!screenLost||!context||gl!==(typeof context.drawArrays==="function"))return;
                if(typeof context.isContextLost==="function"&&context.isContextLost())return;
                screenLost=false;
                watch(context,canvas)
              }
              for(const name of ["contextlost","webglcontextlost"])listen(name,lost,true);
              for(const name of ["contextrestored","webglcontextrestored"])listen(name,restored,true)
            }
            Object.defineProperty(host,"__ltGameProbe",{value:()=>({
              ...progress,status,losses,lost:screenLost?1:0,repainting:repainting?1:0,connected:screen&&contains(screen)?1:0,
              width:screen?width.get.call(screen):0,height:screen?height.get.call(screen):0,
              network:tasks.size
            })});
            function watch(context,canvas){
              if(!context||painted||screenLost||unwatch)return;
              const gl=typeof context.drawArrays==="function";
              progress.context=gl?2:1;
              const restore=new Map();
              unwatch=()=>{
                for(const [name,{wrapped,previous}] of restore)if(context[name]===wrapped){
                  if(previous)Reflect.defineProperty(context,name,previous);
                  else Reflect.deleteProperty(context,name)
                }
                restore.clear();unwatch=null
              };
              const names=gl?["drawArrays","drawElements","drawArraysInstanced","drawElementsInstanced","clear"]:
                ["drawImage","putImageData","fillRect","strokeRect","fill","stroke","fillText","strokeText"];
              for(const name of names){
                if(typeof context[name]!=="function")continue;
                const original=context[name];
                try{
                  const wrapped=function(...args){
                    const result=original.apply(this,args);
                    if(painted||stopped||screenLost||this!==context)return result;
                    progress.draws++;
                    if(name==="clear"&&!(args[0]&context.COLOR_BUFFER_BIT))return result;
                    if((name==="fillRect"||name==="strokeRect")&&(!args[2]||!args[3]))return result;
                    if(name.startsWith("drawArrays")&&!(args[2]>0))return result;
                    if(name.startsWith("drawElements")&&!(args[1]>0))return result;
                    if(name.endsWith("Instanced")&&!(args.at(-1)>0))return result;
                    if(gl&&(context.isContextLost()||
                        context.getParameter(context.DRAW_FRAMEBUFFER_BINDING??context.FRAMEBUFFER_BINDING)))return result;
                    if(contains(canvas)&&width.get.call(canvas)&&height.get.call(canvas)){
                      painted=true;status=1;
                      unwatch?.();
                      if(repainting){repainting=false;reportSurface()}
                    }
                    return result
                  };
                  const previous=Object.getOwnPropertyDescriptor(context,name);
                  context[name]=wrapped;restore.set(name,{wrapped,previous})
                }catch(_){}
              }
            }
            // Export through the same session-scoped filesystem as a game
            // write. No caller-selected paths, native file URLs or album access.
            function exportTarget(canvas,o){
              if(stopped||hidden)throw new Error();
              const w=width.get.call(canvas),h=height.get.call(canvas);
              const x=o.x??0,y=o.y??0,cw=o.width??w-x,ch=o.height??h-y;
              const dw=o.destWidth??cw,dh=o.destHeight??ch,type=o.fileType??"png";
              if(![x,y,cw,ch,dw,dh].every(Number.isFinite)||x<0||y<0||cw<=0||ch<=0||x+cw>w||y+ch>h||
                 dw<1||dh<1||dw>4096||dh>4096||dw*dh>4194304||!["png","jpg"].includes(type))throw new Error();
              const target=doc.createElement("canvas");
              target.width=dw;target.height=dh;
              target.getContext("2d").drawImage(canvas,x,y,cw,ch,0,0,dw,dh);
              const mime=type==="jpg"?"image/jpeg":"image/png";
              const quality=o.quality>0&&o.quality<=1?o.quality:1;
              return {target,mime,quality,type}
            }
            function temporaryPath(type){
              const id=Array.from(host.crypto.getRandomValues(new Uint8Array(16)),b=>b.toString(16).padStart(2,"0")).join("");
              return "wxfile://tmp_"+id+"."+type
            }
            function exportSync(canvas,o){
              const {target,mime,quality,type}=exportTarget(canvas,o);
              const prefix="data:"+mime+";base64,",value=target.toDataURL(mime,quality);
              if(!value.startsWith(prefix)||value.length<=prefix.length||value.length>1398200)throw new Error("canvas export failed");
              const filePath=temporaryPath(type);
              fs.writeFileSync(filePath,value.slice(prefix.length),"base64");
              return filePath
            }
            async function exportCanvas(canvas,o){
              const {target,mime,quality,type}=exportTarget(canvas,o);
              const blob=await new Promise(resolve=>target.toBlob(resolve,mime,quality));
              if(!blob||blob.type!==mime||!blob.size||blob.size>1048576)throw new Error();
              const data=await blob.arrayBuffer();
              const filePath=temporaryPath(type);
              if(stopped||hidden)throw new Error();
              await fs.writeFile({filePath,data});
              return {tempFilePath:filePath}
            }
            function createCanvas(offscreen=false){
              const canvas=doc.createElement("canvas");
              // Keep the native storage setters and rendering/export methods on
              // each instance. Allow the adapter's own prototype and listeners.
              Object.defineProperties(canvas,{width,height});
              for(const key of ["getContext","toDataURL","toBlob"]){
                if(typeof nativeCanvas[key]==="function")canvas[key]=nativeCanvas[key].bind(canvas)
              }
              canvas.width=info.window.windowWidth;canvas.height=info.window.windowHeight;
              canvas.requestAnimationFrame=frame;canvas.cancelAnimationFrame=cancelFrame;
              canvas.toTempFilePathSync=(o={})=>exportSync(canvas,o);
              canvas.toTempFilePath=(o={})=>{
                exportCanvas(canvas,o).then(
                  result=>success("toTempFilePath",o,result),
                  ()=>reject("toTempFilePath",o,"unable to export canvas"))
              };
              if(!painted)progress.canvases++;
              if(!offscreen&&!screen){
                screen=canvas;trackSurface(canvas);doc.body.appendChild(canvas);
                const original=canvas.getContext;
                canvas.getContext=(...args)=>{
                  const context=original(...args);
                  if(context){screenContext=context;watch(context,canvas)}
                  else if(!painted&&/webgl/i.test(String(args[0])))status=-4;
                  if(context&&status===-4)status=0;
                  return context
                };
                game.canvas=canvas
              }
              return canvas
            }
            wx.createCanvas=()=>createCanvas();
            wx.createOffscreenCanvas=(options={})=>{
              const canvas=createCanvas(true);
              for(const key of ["width","height"])if(Number.isInteger(options[key])&&options[key]>0&&options[key]<=8192)canvas[key]=options[key];
              return canvas
            };
            wx.createImage=()=>{
              const image=new host.Image();image.crossOrigin="anonymous";
              // Freeze the cohort at first paint, not its load results.
              // Adapters also allocate placeholder images without a source.
              if(!painted&&!losses){
                progress.images++;
                const remove=host.EventTarget.prototype.removeEventListener.bind(image);
                const settle=event=>{
                  remove("load",settle);
                  remove("error",settle);
                  if(event.type==="load")progress.loaded++;else progress.imageErrors++
                };
                image.addEventListener("load",settle);
                image.addEventListener("error",settle)
              }
              return image
            };
            wx.loadFont=name=>{
              try{
                const url=new URL(name,doc.baseURI);
                if(!["wxapp:","wxfile:"].includes(url.protocol)||url.username||url.password)return null;
                const family="LocalFont"+(++counter),font=new FontFace(family,"url("+JSON.stringify(url.href)+")");
                doc.fonts.add(font);font.load().catch(()=>doc.fonts.delete(font));return family
              }catch(_){return null}
            };
            function point(t){
              const rect=bounds.call(screen);
              const x=(t.clientX-rect.left)*info.window.windowWidth/(rect.width||info.window.windowWidth);
              const y=(t.clientY-rect.top)*info.window.windowHeight/(rect.height||info.window.windowHeight);
              return {identifier:t.identifier,clientX:x,clientY:y,pageX:x,pageY:y,
                screenX:t.screenX??x,screenY:t.screenY??y,force:t.force||0}
            }
            for(const name of ["Start","Move","End","Cancel"]){
              doc.addEventListener("touch"+name.toLowerCase(),event=>{
                if(hidden||!screen||event.target!==screen)return;
                if(event.cancelable)event.preventDefault();
                fire("Touch"+name,{timeStamp:event.timeStamp,touches:Array.from(event.touches,point),
                  changedTouches:Array.from(event.changedTouches,point)})
              },{passive:false,capture:true})
            }
            if(!("ontouchstart" in host)){
              for(const [kind,name] of [["down","Start"],["move","Move"],["up","End"],["cancel","Cancel"]]){
                doc.addEventListener("pointer"+kind,e=>{
                  if(hidden||e.target!==screen||e.pointerType!=="mouse"||(kind==="move"&&!e.buttons))return;
                  const p={...point(e),identifier:e.pointerId};
                  fire("Touch"+name,{timeStamp:e.timeStamp,touches:/End|Cancel/.test(name)?[]:[p],changedTouches:[p]})
                })
              }
            }

            wx.createInnerAudioContext=()=>{
              const audio=new host.Audio(),context={};
              audios.add(audio);
              for(const [key,prop] of Object.entries({src:"src",volume:"volume",loop:"loop",autoplay:"autoplay",playbackRate:"playbackRate",
                  currentTime:"currentTime",duration:"duration",paused:"paused"})){
                Object.defineProperty(context,key,{get:()=>audio[prop],set:v=>{audio[prop]=v}})
              }
              for(const [name,kind] of Object.entries({Canplay:"canplay",Play:"play",Pause:"pause",Ended:"ended",Error:"error",
                  TimeUpdate:"timeupdate",Waiting:"waiting",Seeking:"seeking",Seeked:"seeked"})){
                const listeners=new Set();
                audio.addEventListener(kind,()=>send(listeners,kind==="error"?{errMsg:"audio unavailable"}:{}));
                context["on"+name]=fn=>add(listeners,fn);context["off"+name]=fn=>remove(listeners,fn)
              }
              const stop=new Set();
              context.onStop=fn=>add(stop,fn);context.offStop=fn=>remove(stop,fn);
              context.play=()=>{if(!hidden)audio.play().catch(()=>{})};
              context.pause=()=>audio.pause();
              context.stop=()=>{audio.pause();audio.currentTime=0;send(stop,{})};
              context.seek=seconds=>{audio.currentTime=seconds};
              context.destroy=()=>{audios.delete(audio);audio.pause();audio.removeAttribute("src");audio.load()};
              return context
            };

            // Resolve only package-local modules, including compiled define/require
            // factories. Publish the cache before evaluation to support cycles.
            const registry=new Map(),cache=new Map();
            function canonical(value,base=""){
              if(typeof value!=="string"||!value||value.length>512||/[\\:%?#\0]/.test(value))unavailable(-2);
              const items=value.startsWith(".")?base.split("/").slice(0,-1):[];
              for(const part of value.split("/")){
                if(!part||part===".")continue;
                if(part===".."){if(!items.length)unavailable(-2);items.pop()}
                else items.push(part)
              }
              if(!items.length||items[0].startsWith("__dual__")||items[0].startsWith("__publiclib__"))unavailable(-2);
              return items.join("/")
            }
            function define(id,factory){
              const key=canonical(id);
              if(registry.has(key)||typeof factory!=="function"||registry.size>=8192)unavailable(-2);
              registry.set(key,factory)
            }
            function compile(text){
              // Scope is an adapter namespace, not a security boundary. It supports
              // games which install window/document properties on GameGlobal.
              return Function("scope","with(scope){return function(require,module,exports,define,requirePlugin,__filename,__dirname){\n"+text+"\n}}")(game)
            }
            const plugin=dependencies.requirePlugin;
            function load(id,parent=""){
              const path=canonical(id,parent);
              const key=[path,path+".js",path+"/index.js"].find(k=>registry.has(k)||cache.has(k)||has(scripts,k));
              if(!key)unavailable(-2);
              if(cache.has(key))return cache.get(key).exports;
              if(!painted)progress.modules++;
              const mod={exports:{},id:key,loaded:false};cache.set(key,mod);
              try{
                const factory=registry.get(key)||compile(scripts[key]);
                const local=name=>load(name,key);
                mod.require=local;
                factory.call(mod.exports,local,mod,mod.exports,define,plugin,key,key.split("/").slice(0,-1).join("/"));
                mod.loaded=true;return mod.exports
              }catch(e){cache.delete(key);throw e}
            }
            \#(MiniGameModules.source)
            \#(MiniGameWorkers.source)
            for(const key of [
              "Object","Function","Array","Number","String","Boolean","Symbol","BigInt",
              "Math","Date","RegExp","JSON","Error","TypeError","RangeError","ReferenceError","SyntaxError","URIError","EvalError",
              "Promise","Map","Set","WeakMap","WeakSet","Proxy","Reflect",
              "ArrayBuffer","DataView","Int8Array","Uint8Array","UintClampedArray",
              "Int16Array","Uint16Array","Int32Array","Uint32Array","Float32Array","Float64Array",
              "BigInt64Array","BigUint64Array","Intl",
              "isNaN","isFinite","parseInt","parseFloat","escape","unescape","encodeURI","decodeURI",
              "URLSearchParams","ImageData","Event","CustomEvent","EventTarget","DOMException",
              "AbortController","AbortSignal","HTMLElement","HTMLCanvasElement","HTMLImageElement","HTMLVideoElement",
              "AudioContext","webkitAudioContext","OffscreenCanvas","crypto","structuredClone"
            ]){
              if(host[key]!==undefined)game[key]=host[key];
            }
            if(typeof host.queueMicrotask==="function")game.queueMicrotask=host.queueMicrotask.bind(host);
            game.screen={
              width:info.window.windowWidth,height:info.window.windowHeight,
              availWidth:info.window.windowWidth,availHeight:info.window.windowHeight,
              colorDepth:24,pixelDepth:24
            };
            game.location={
              href:"https://game.local/",origin:"https://game.local",protocol:"https:",
              host:"game.local",hostname:"game.local",port:"",pathname:"/",search:"",hash:""
            };
            Object.assign(game,{GameGlobal:game,wx,window:game,global:game,self:game,globalThis:game,document:doc,
              require:load,define,requirePlugin:plugin,console:host.console,navigator:host.navigator,
              innerWidth:info.window.windowWidth,innerHeight:info.window.windowHeight,devicePixelRatio:info.window.pixelRatio,
              isIOSHighPerformanceMode:isIOS,isIOSHighPerformanceModePlus:isIOS,isWKWebView:true,
              TextDecoder:host.TextDecoder,TextEncoder:host.TextEncoder,URL:host.URL,Blob:host.Blob,
              performance:clock,Image:host.Image,Audio:host.Audio,WebGLRenderingContext:host.WebGLRenderingContext,
              WebGL2RenderingContext:host.WebGL2RenderingContext,CanvasRenderingContext2D:host.CanvasRenderingContext2D,
              requestAnimationFrame:frame,cancelAnimationFrame:cancelFrame,
              ...(wxWasm?{WXWebAssembly:wxWasm,WebAssembly:nativeWasm}:{})});
            for(const key of ["atob","btoa","decodeURIComponent",
                              "encodeURIComponent","addEventListener","removeEventListener","dispatchEvent"]){
              game[key]=host[key].bind(host)
            }
            host.GameGlobal=game;
            host.wx=wx;
            host.isIOSHighPerformanceMode=isIOS;
            host.isIOSHighPerformanceModePlus=isIOS;
            if(wxWasm)host.WXWebAssembly=wxWasm;
            const pluginCodes=await dependencies.boot(load);
            if(stopped)return [-1,...pluginCodes];
            host.addEventListener("error",event=>{if(event.error){fail(event.error);report(event.error)}});
            host.addEventListener("unhandledrejection",event=>{
              if(stopped)return;
              if(!painted)report(event.reason);
              else if(event.reason)pushDiag("async",event.reason)
            });
            try{
              if(typeof scripts["game.js"]!=="string")unavailable(-2);
              const entry=compile(scripts["game.js"]);
              delete scripts["game.js"];
              const main={exports:{},id:"game.js"};
              entry.call(game,load,main,main.exports,define,plugin,"game.js","");
              if(registry.has("game.js")&&!cache.has("game.js"))load("game.js");
              if(!hidden)queueMicrotask(()=>fire("Show",copy(entered)));
              return [status,...pluginCodes]
            }catch(e){stop();return [fail(e),...pluginCodes]}
          }});
        })(globalThis);
        """#
}
#endif
