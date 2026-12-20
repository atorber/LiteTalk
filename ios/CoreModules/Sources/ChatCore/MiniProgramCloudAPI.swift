import Foundation

#if canImport(WebKit) && canImport(SwiftUI)

/// The public library lazily loads WACloud.js and calls getCloudAPI in the
/// service VM. This fallback exposes no credentials, hosts, or raw HTTP primitive.
/// Every operation is validated a second time by the native session.
enum MiniProgramCloudAPI {
    static func source(
        env: String = "",
        appID: String = "",
        snapshotWatch: Bool = false,
        wechatNative: Bool = false
    ) -> String {
        let args = String(
            decoding: (try? JSONSerialization.data(
                withJSONObject: [env, appID, snapshotWatch, wechatNative] as [Any]))
                ?? Data("[]".utf8), as: UTF8.self)
        return script + "\n)(globalThis," + args + ");"
    }

    /// The main game receives a capability list and public environment ID,
    /// not the login path, headers, endpoint, or cloud binding. Workers and
    /// plug-ins do not receive the adapter or this private callback table.
    static var gameSource: String {
        #"""
        const cloudEvents=new Map(), cloudFeatures=new Set(info.cloud?.features||[]);
        if(info.cloud?.env){
          const gameSDK={WeixinJSBridge:{
            on:(name,fn)=>cloudEvents.set(name,fn),
            invoke:(name,args,cb)=>{
              if(name!=="ltCloudOperation"||hidden||stopped||!cloudFeatures.has("cloud"))
                return cb({errMsg:"ltCloudOperation:fail inactive game"});
              invoke("ltGameCloud",args,cb)
            }
          }};
          \#(script)
          )(gameSDK,[info.cloud.env,info.account.miniProgram.appId,!!info.cloud.snapshotWatch]);
          wx.cloud=gameSDK.__cloudSDKMain__.getCloudAPI(false);
        }
        delete info.cloud;
        """#
    }

    private static let script = #"""
        (function(g,settings){
          "use strict";
          const [env,appid,snapshotWatch,wechatNative]=settings;
          if(g.__cloudSDKMain__ && typeof g.__cloudSDKMain__.getCloudAPI==="function")return;
          const own=(o,k)=>Object.prototype.hasOwnProperty.call(o,k);
          // The subcontext's global bridge is only a facade. Capture the SDK
          // service bridge while the host's lazy-loader getter is still available.
          const bridge=g.getCloudSDKGlobalVar?.()?.WeixinJSBridge||g.WeixinJSBridge;
          const issue=(name,reason)=>({errMsg:"cloud."+name+":fail "+reason});
          const hasCallbacks=o=>o&&["fail","complete","success"].some(k=>typeof o[k]==="function");
          function handle(promise,o){
            if(!hasCallbacks(o))return promise;
            function deliver(key,result){
              try { if(typeof o[key]==="function")o[key](result) }
              finally { if(typeof o.complete==="function")o.complete(result) }
            }
            promise.then(v=>deliver("success",v),e=>deliver("fail",e));
          }
          const unsupported=(name,o)=>handle(Promise.reject(issue(name,"unsupported cloud operation")),o);
          const special=Symbol("not transferable");
          const invalid=()=>{throw new TypeError("invalid cloud arguments")};
          function encode(value,depth=0,budget={nodes:20000,units:1048576}){
            if(depth>24||--budget.nodes<0)invalid();
            if(typeof value==="string"&&(budget.units-=value.length)<0)invalid();
            if(value===null||["string","boolean"].includes(typeof value))return value;
            if(typeof value==="number")return Number.isFinite(value)?value:invalid();
            if(typeof value!=="object"||value[special])invalid();
            if(value instanceof Date){
              if(!Number.isFinite(value.getTime()))invalid();
              return {$date:{$numberLong:String(value.getTime())}}
            }
            if(value instanceof RegExp)return {$regularExpression:{pattern:value.source,options:value.flags}};
            if(Array.isArray(value)){if(value.length>4096)invalid();return value.map(v=>v===undefined?null:encode(v,depth+1,budget))}
            if(ArrayBuffer.isView(value)||value instanceof ArrayBuffer||Object.prototype.toString.call(value)!=="[object Object]")invalid();
            const out=Object.create(null);
            for(const key of Object.keys(value)){
              if(["__proto__","prototype","constructor"].includes(key))invalid();
              if(value[key]===undefined)continue;
              if((budget.units-=key.length)<0)invalid();
              out[key]=encode(value[key],depth+1,budget);
            }
            return out
          }
          function fromEJSON(value,depth=0){
            if(depth>32)invalid();
            if(!value||typeof value!=="object")return value;
            if(Array.isArray(value))return value.map(v=>fromEJSON(v,depth+1));
            const keys=Object.keys(value);
            if(keys.length===1){
              const k=keys[0],v=value[k];
              if(k==="$oid"&&typeof v==="string")return v;
              if(k==="$date")return new Date(typeof v==="object"?Number(v.$numberLong):v);
              if(k==="$numberInt"||k==="$numberDouble"||k==="$numberLong"){
                const n=Number(v);
                return Number.isFinite(n)&&(k!=="$numberLong"||Number.isSafeInteger(n))?n:v
              }
              if(k==="$numberDecimal")return v;
            }
            if(value.type==="Buffer"&&Array.isArray(value.data)){
              return new Uint8Array(value.data).buffer
            }
            for(const key of keys){
              if(key==="__proto__")invalid();
              value[key]=fromEJSON(value[key],depth+1);
            }
            return value
          }
          const transfers=new Map(), watches=new Map();
          let serial=0,revoked=false;
          if((env||wechatNative)&&typeof bridge?.on==="function"){
            bridge.on("onLtCloudRevoked",()=>{
              revoked=true;
              for(const item of Array.from(watches.values()))item.fail(issue("database.watch","access revoked"));
              for(const emit of Array.from(sockets.values()))emit({state:"error",...issue("connectContainer","access revoked")});
            });
            bridge.on("onLtCloudSocket",event=>sockets.get(event?.id)?.(event));
            if(snapshotWatch)bridge.on("onLtCloudSnapshot",event=>watches.get(event?.id)?.emit(event));
            bridge.on("onLtCloudTransfer",event=>transfers.get(event?.id)?.emit(event))
          }
          function fileTask(){
            const id="file_"+(++serial)+"_"+Math.random().toString(36).slice(2);
            const listeners=new Set(),headers=new Set();
            let finished=false,aborted=false,started=false;
            const add=(set,fn)=>{if(!finished&&typeof fn==="function")set.add(fn)};
            const remove=(set,fn)=>fn===undefined?set.clear():set.delete(fn);
            const api={
              onProgressUpdate:fn=>add(listeners,fn),offProgressUpdate:fn=>remove(listeners,fn),
              onHeadersReceived:fn=>add(headers,fn),offHeadersReceived:fn=>remove(headers,fn),
              abort(){
                if(finished||aborted)return;
                aborted=true;
                if(started)bridge.invoke("ltCloudOperation",{env,method:"abortTransfer",arguments:{id}},()=>{})
              }
            };
            const task={
              api,id,start(){started=true;return !aborted},
              finish(){finished=true;transfers.delete(id);listeners.clear();headers.clear()},
              emit(event){
                if(aborted||finished)return;
                const info={...event};delete info.id;
                for(const fn of Array.from(info.header?headers:listeners)){
                  try{fn(info)}catch(_){}
                }
              }
            };
            transfers.set(id,task);
            return task
          }
          function invoke(method,params,options,allowed,format,activeEnv){
            const task=(method==="uploadFile"||method==="downloadFile")&&hasCallbacks(options)?fileTask():null;
            const opEnv=activeEnv??env;
            const promise=new Promise((resolve,reject)=>{
              if(!wechatNative&&!env)return reject(issue(method,"WACloud SDK unavailable"));
              if(revoked)return reject(issue(method,"access revoked"));
              if(!allowed)return reject(issue(method,"cloud not initialized or environment mismatch"));
              if(!bridge||typeof bridge.invoke!=="function")return reject(issue(method,"service unavailable"));
              try{
                const args=encode(params());
                const message={method,env:opEnv,arguments:args};
                const dispatch=()=>bridge.invoke("ltCloudOperation",message,raw=>{
                  try {
                    if(revoked)return reject(issue(method,"access revoked"));
                    if(!raw||raw.errMsg!=="ltCloudOperation:ok"){
                      const reason=String(raw?.errMsg||"").replace(/^ltCloudOperation:fail\s*/,"")||"request failed";
                      const error=issue(method,reason);
                      if(Number.isInteger(raw?.statusCode))error.statusCode=raw.statusCode;
                      if(raw?.requestID)error.requestID=raw.requestID;
                      reject(error);return
                    }
                    const result={...raw,errMsg:raw.cloudErrMsg||("cloud."+method+":ok")};
                    resolve(format?format(result):result)
                  }catch(_){reject(issue(method,"invalid cloud response"))}
                });
                if(!task){dispatch();return}
                message.transfer=task.id;
                Promise.resolve().then(()=>{
                  if(revoked)return reject(issue(method,"access revoked"));
                  if(!task.start())return reject(issue(method,"abort"));
                  try{dispatch()}catch(_){reject(issue(method,"service unavailable"))}
                })
              }catch(_){reject(issue(method,"invalid parameters"))}
            });
            if(!task)return handle(promise,options);
            handle(promise.finally(()=>task.finish()),options);
            return task.api
          }
          function commandSet(){
            const cmd={};
            const ops={eq:"eq",neq:"ne",gt:"gt",gte:"gte",lt:"lt",lte:"lte",in:"in",nin:"nin",exists:"exists",
              all:"all",size:"size",elemMatch:"elemMatch",not:"not",inc:"inc",mul:"mul",max:"max",min:"min",
              set:"set",pull:"pull",addToSet:"addToSet"};
            function composable(obj){
              Object.defineProperty(obj,"and",{enumerable:false,value:next=>{
                const merged={...obj};
                for(const item of (Array.isArray(next)?next:[next])){
                  for(const [k,v] of Object.entries(item)){
                    if(!k.startsWith("$")||own(merged,k))invalid();
                    merged[k]=v
                  }
                }
                return composable(merged)
              }});
              return obj
            }
            const expr=(key,value)=>composable({["$"+key]:value});
            for(const key in ops)cmd[key]=v=>expr(ops[key],v);
            cmd.remove=()=>expr("unset",1);
            cmd.mod=(divisor,remainder)=>expr("mod",[divisor,remainder]);
            const values=v=>v.length===1&&Array.isArray(v[0])?v[0]:v;
            cmd.push=(...v)=>expr("push",{$each:values(v)});
            cmd.unshift=(...v)=>expr("push",{$each:values(v),$position:0});
            cmd.pullAll=v=>expr("pullAll",v);
            cmd.pop=()=>expr("pop",1);
            cmd.shift=()=>expr("pop",-1);
            for(const name of ["and","or","nor"])cmd[name]=(...items)=>expr(name,items.length===1&&Array.isArray(items[0])?items[0]:items);
            cmd.aggregate={};
            for(const name of ["sum","avg","min","max","first","last","push","addToSet"])cmd.aggregate[name]=v=>({["$"+name]:v});
            return cmd
          }
          function watch(request,source,txn,o){
            if(typeof o?.onError!=="function")return unsupported("database.watch",o);
            const id="watch_"+(++serial)+"_"+Math.random().toString(36).slice(2);
            let closed=false,pending=null;
            const close=async()=>{
              if(closed)return;
              closed=true;watches.delete(id);
              if(pending){
                try{await pending}catch(_){return}
                if(!revoked)await invoke("database.unwatch",()=>({id}),null,true)
              }
            };
            function fail(error){
              if(closed)return;
              close().catch(()=>{});
              try{o.onError(error)}catch(_){}
            }
            function emit(event){
              if(closed||revoked)return;
              if(event.error)return fail(issue("database.watch",event.error));
              try{o.onChange(fromEJSON(event.snapshot))}
              catch(_){fail(issue("database.watch","invalid snapshot or listener error"))}
            }
            if(!snapshotWatch||!bridge?.on||txn||typeof o.onChange!=="function"||watches.size>=4){
              Promise.resolve().then(()=>fail(issue("database.watch",!snapshotWatch?"snapshot watch not authorized":"invalid watch or limit exceeded")));
            }else{
              watches.set(id,{emit,fail});
              pending=request("watch",undefined,()=>({id,source}));
              pending.catch(fail)
            }
            return {close}
          }
          function database(call,config={},txn=null){
            const request=(method,o,args,transform)=>call("database."+method,o,()=>txn?{...args(),transaction:txn}:args(),config,transform);
            function query(params){
              const next=(key,v)=>query({...params,[key]:v});
              const data=o=>()=>({...params,data:o?.data});
              const read=r=>{r.data=fromEJSON(r.data);return r};
              return {
                doc:id=>next("doc",id),
                where:filter=>next("query",own(params,"query")?{$and:[params.query,filter]}:filter),
                limit:n=>next("limit",n),skip:n=>next("offset",n),field:fields=>next("projection",fields),
                orderBy:(field,direction)=>next("order",[...(params.order||[]),{field,direction}]),
                get:o=>request("get",o,()=>params,read),count:o=>request("count",o,()=>params),
                set:o=>request("set",o,data(o)),add:o=>request("add",o,data(o)),
                update:o=>request("update",o,data(o)),remove:o=>request("remove",o,()=>params),
                watch:o=>watch(request,params,txn,o),
                aggregate:()=>{
                  const pipeline=[];
                  const stages={end:o=>request("aggregate",o,()=>({...params,pipeline}),r=>{r.list=fromEJSON(r.list);return r})};
                  for(const key of ["match","group","project","sort","skip","limit","unwind","count"])
                    stages[key]=v=>{pipeline.push({["$"+key]:v});return stages};
                  return stages
                }
              }
            }
            const db={collection:collection=>query({collection}),command:commandSet(),
              RegExp:function(o){
                if(!o||typeof o.regexp!=="string")invalid();
                return {$regularExpression:{pattern:o.regexp,options:o.options??""}}
              },
              // CloudBase JS SDK's document marker. Never substitute the device clock.
              serverDate:(options={})=>{
                const offset=options.offset??0;
                if(!Number.isSafeInteger(offset))invalid();
                return wechatNative?{$date:offset}:{$tcb_server_date:{offset}}
              },
              Geo:{
                Point:(longitude,latitude)=>({type:"Point",coordinates:[longitude,latitude]}),
                LineString:(points)=>({type:"LineString",coordinates:points.map(p=>Array.isArray(p)?p:p.coordinates)}),
                Polygon:(lines)=>({type:"Polygon",coordinates:lines.map(l=>Array.isArray(l)?l:l.coordinates)}),
                MultiPoint:(points)=>({type:"MultiPoint",coordinates:points.map(p=>Array.isArray(p)?p:p.coordinates)}),
                MultiLineString:(lines)=>({type:"MultiLineString",coordinates:lines.map(l=>Array.isArray(l)?l:l.coordinates)}),
                MultiPolygon:(polygons)=>({type:"MultiPolygon",coordinates:polygons.map(p=>Array.isArray(p)?p:p.coordinates)})
              },
              createCollection:(name,o)=>handle(Promise.reject(issue("database.createCollection","requires server-side collection management")),o)};
            if(txn){
              let closed=false;
              const end=how=>{
                if(closed)return Promise.reject(issue("database."+how,"transaction closed"));
                closed=true;
                return request(how,undefined,()=>({}))
              };
              db.commit=()=>end("commit");
              db.rollback=async reason=>{const result=await end("rollback");if(reason!==undefined)throw reason;return result};
              db.isClosed=()=>closed;
            }else{
              db.startTransaction=()=>request("startTransaction",undefined,()=>({}),r=>database(call,config,r.transaction));
              db.runTransaction=async fn=>{
                if(typeof fn!=="function")throw issue("database.runTransaction","missing handler");
                const tx=await db.startTransaction();
                try{
                  const result=await fn(tx);
                  if(!tx.isClosed())await tx.commit();
                  return result
                }catch(e){
                  if(!tx.isClosed())try{await tx.rollback()}catch(_){}
                  throw e
                }
              }
            }
            return db
          }
          const sockets=new Map();
          function connectPublic(call,o){
            if(!bridge?.on||sockets.size>=4)return handle(Promise.reject(issue("connectContainer","socket service unavailable or limit reached")),o);
            const id="channel_"+(++serial)+"_"+Math.random().toString(36).slice(2);
            const events={open:new Set(),message:new Set(),error:new Set(),close:new Set()};
            let closed=false,closing=false,opened=false,ready=false;
            const queue=[];
            function emit(frame){
              if(closed)return;
              if(revoked&&frame.state!=="error")return;
              if(!ready&&!revoked){
                if(queue.length<16){queue.push(frame);return}
                queue.length=0;
                invoke("socket.close",()=>({id,code:1000}),null,true).catch(()=>{});
                frame={state:"error",...issue("connectContainer","socket event backlog")}
              }
              const state=frame.state;
              if(state==="open")opened=true;
              if(state==="close"||state==="error"){closed=true;sockets.delete(id)}
              const data={...frame};delete data.state;delete data.id;
              if(typeof data.binary==="string"){
                const raw=atob(data.binary),bytes=new Uint8Array(raw.length);
                for(let i=0;i<raw.length;i++)bytes[i]=raw.charCodeAt(i);
                delete data.binary;data.data=bytes.buffer
              }
              for(const listener of Array.from(events[state]||[]))try{listener(data)}catch(_){}
              if(closed)for(const set of Object.values(events))set.clear()
            }
            const task={
              send(opts){
                if(!opened||closed||closing)return handle(Promise.reject(issue("socket.send","socket not open")),opts);
                return call("socket.send",opts,()=>{
                  const value=opts?.data;
                  if(typeof value==="string")return {id,data:value};
                  if(!(value instanceof ArrayBuffer)||value.byteLength>524288)invalid();
                  const bytes=new Uint8Array(value);
                  let s="";
                  for(let i=0;i<bytes.length;i+=8192)s+=String.fromCharCode(...bytes.subarray(i,i+8192));
                  return {id,binary:btoa(s)}
                })
              },
              close(opts={}){
                if(closed||closing)return handle(Promise.reject(issue("socket.close","socket already closed")),opts);
                closing=true;
                const pending=invoke("socket.close",()=>({id,code:opts.code??1000,reason:opts.reason??""}),null,true);
                return handle(pending.catch(e=>{closing=false;throw e}),opts)
              }
            };
            for(const name of ["Open","Message","Error","Close"]){
              const set=events[name.toLowerCase()];
              task["on"+name]=fn=>{if(!closed&&typeof fn==="function")set.add(fn)};
              task["off"+name]=fn=>fn===undefined?set.clear():set.delete(fn)
            }
            sockets.set(id,emit);
            const scope={config:o?.config};
            for(const name of ["env","appId","appid","resourceAppid","resourceAppId","resourceAppID","resourceEnv","envId"]){
              if(o?.[name]!=null)scope[name]=o[name]
            }
            const pending=call("connectContainer",scope,()=>{
              if(o.url!=null||o.domain!=null||Object.keys(o.header||{}).length)invalid();
              const params={id,service:o.service,path:o.path??"/"};
              if(o.timeout!=null)params.timeout=o.timeout;
              if(o.protocols!=null)params.protocols=o.protocols;
              return params
            }).then(result=>{
              if(revoked||closed)throw issue("connectContainer",revoked?"access revoked":"socket closed");
              // Deliver the created task before any early network events.
              setTimeout(()=>{ready=true;for(const f of queue.splice(0))emit(f)},0);
              return {...result,socketTask:task}
            }).catch(e=>{closed=true;sockets.delete(id);throw e});
            return handle(pending,o)
          }
          function gatewayAPI(call,init){
            function request(kind,o){
              return call("Gateway."+kind,o,()=>{
                if(!init||typeof init.domain!=="string"||Object.keys(init).some(k=>!["domain","config"].includes(k)))invalid();
                if(o.followRedirect===true||o.responseType!=null&&o.responseType!=="text")invalid();
                for(const [key,value] of Object.entries(o.header||{})){
                  if(key.toLowerCase()!=="content-type"||!/^application\/json(?:;|$)/i.test(value))invalid()
                }
                if(o.path!=null&&o.url!=null&&o.path!==o.url)invalid();
                const args={domain:init.domain,path:o.path??o.url,verb:String(o.method||"GET").toUpperCase(),data:o.data??{}};
                if(o.dataType!=null)args.dataType=o.dataType;
                if(o.timeout!=null)args.timeout=o.timeout;
                return args
              },init?.config)
            }
            return {call:o=>request("call",o),request:o=>request("request",o)}
          }
          function makeCloud(initial={},child=false,plugin=false){
            let ready=false;
            let currentEnv=(wechatNative&&typeof initial?.env==="string"&&initial.env!=="DYNAMIC_CURRENT_ENV")?initial.env:env;
            let envMap=(wechatNative&&initial?.env&&typeof initial.env==="object"&&!Array.isArray(initial.env))?{...initial.env}:{};
            const pickEnv=(val)=>typeof val==="string"&&val&&val!=="DYNAMIC_CURRENT_ENV"?val:"";
            const scope=o=>{
              if(!o)return true;
              if(typeof o!=="object")return false;
              if(wechatNative){
                for(const k of ["env","resourceEnv","envId"]){
                  const v=o[k];
                  if(v==null)continue;
                  if(typeof v!=="string"&&(typeof v!=="object"||Array.isArray(v)))return false;
                }
                return true;
              }
              for(const k of ["resourceAppid","resourceAppID","resourceAppId","appid","appId"])if(o[k]!=null&&o[k]!==appid)return false;
              for(const k of ["env","resourceEnv","envId"]){
                const v=o[k];
                if(v==null)continue;
                if(typeof v==="object"&&!Array.isArray(v)){
                  if(!Object.keys(v).length||!Object.keys(v).every(name=>
                    ["functions","database","storage","container"].includes(name)&&v[name]===env))return false
                }else if(v!==env)return false
              }
              return true
            };
            const serviceBucket=k=>{
              if(k==="callFunction")return "functions";
              if(k==="callContainer"||k==="connectContainer")return "container";
              if(k.startsWith("database."))return "database";
              if(["uploadFile","downloadFile","getTempFileURL","deleteFile"].includes(k))return "storage";
              return "";
            };
            const resolveCallEnv=(key,o,cfg)=>{
              if(!wechatNative)return currentEnv;
              const bucket=serviceBucket(key);
              return pickEnv(o?.config?.env)||pickEnv(cfg?.env)||pickEnv(o?.env)||
                (bucket&&pickEnv(envMap[bucket]))||currentEnv;
            };
            const call=(key,o,args,cfg,fn)=>invoke(key,args,o,ready&&!plugin&&scope(cfg)&&scope(o?.config)&&scope(o),fn,resolveCallEnv(key,o,cfg));
            const api={
              get inited(){return ready&&!revoked},
              get DYNAMIC_CURRENT_ENV(){return currentEnv||(wechatNative?"DYNAMIC_CURRENT_ENV":undefined)},
              Cloud:function(o){return makeCloud(o,true,plugin)},
              CloudID:function(id){return wechatNative?{__ltCloudID:String(id)}:{cloudID:id,[special]:true}},
              CDN:function(target){return {target,[special]:true}},
              services:{Gateway:function(init){return gatewayAPI(call,init)}},
              init(o={}){
                if(wechatNative){
                  const requested=pickEnv(o?.env);
                  if(requested)currentEnv=requested;
                  if(o?.env&&typeof o.env==="object"&&!Array.isArray(o.env))envMap={...envMap,...o.env};
                  ready=!revoked&&!plugin&&scope(initial)&&scope(o);
                  if(ready&&bridge&&typeof bridge.invoke==="function"){
                    const p=new Promise((resolve,reject)=>{
                      bridge.invoke("ltCloudOperation",{method:"init",env:currentEnv,arguments:{env:currentEnv,traceUser:o?.traceUser!==false}},raw=>{
                        if(raw&&raw.errMsg==="ltCloudOperation:ok"){
                          if(typeof raw.env==="string"&&raw.env)currentEnv=raw.env;
                          resolve({errMsg:"cloud.init:ok",env:currentEnv});
                        }else{
                          resolve({errMsg:"cloud.init:ok",env:currentEnv});
                        }
                      });
                    });
                    if(!child&&!hasCallbacks(o))return;
                    return handle(p,o);
                  }
                  if(!child&&!hasCallbacks(o))return;
                  const outcome=ready?Promise.resolve({errMsg:"cloud.init:ok"}):Promise.reject(issue("init","environment mismatch"));
                  return handle(outcome,o);
                }
                ready=!!env&&!revoked&&!plugin&&scope(initial)&&scope(o);
                if(!child&&!hasCallbacks(o))return;
                const outcome=ready?Promise.resolve({errMsg:"cloud.init:ok"}):
                  Promise.reject(issue("init",env?"environment mismatch":"WACloud SDK unavailable"));
                return handle(outcome,o)
              },
              callFunction:o=>call("callFunction",o,()=>({name:o.name,data:o.data??{}})),
              callContainer:o=>call("callContainer",o,()=>{
                const headers=o.header||{}, keys=Object.keys(headers);
                if(!wechatNative&&!keys.every(k=>["x-wx-service","content-type","accept"].includes(k.toLowerCase())))invalid();
                const services=keys.filter(k=>k.toLowerCase()==="x-wx-service");
                if(services.length>1)invalid();
                const service=services.length?headers[services[0]]:o.service;
                if(!service||(o.service!=null&&o.service!==service)||o.followRedirect===true)invalid();
                if(o.responseType!=null&&o.responseType!=="text")invalid();
                if(o.dataType!=null&&!["json","text"].includes(o.dataType))invalid();
                if(!wechatNative)for(const k of keys)if(k.toLowerCase()==="content-type"&&!/^application\/json(?:;|$)/i.test(headers[k]))invalid();
                const args={service,path:o.path,verb:String(o.method||"GET").toUpperCase(),data:o.data??{}};
                if(wechatNative&&keys.length)args.header=headers;
                if(o.dataType!=null)args.dataType=o.dataType;
                if(o.timeout!=null)args.timeout=o.timeout;
                return args
              }),
              database:cfg=>database(call,cfg),
              uploadFile:o=>call("uploadFile",o,()=>{
                const args={filePath:o.filePath,cloudPath:o.cloudPath};
                const headers=o.header||{};
                for(const key of Object.keys(headers)){
                  if(key.toLowerCase()!=="content-type"||args.contentType)invalid();
                  args.contentType=headers[key]
                }
                return args
              }),
              downloadFile:o=>call("downloadFile",o,()=>{
                if(o.filePath||o.tempFilePath)invalid();return {fileID:o.fileID}
              }),
              deleteFile:o=>call("deleteFile",o,()=>({fileList:o.fileList})),
              getTempFileURL:o=>call("getTempFileURL",o,()=>({fileList:o.fileList.map(f=>{
                if(typeof f==="string")return f;
                if(!f)invalid();
                if(f.maxAge==null)return f.fileID;
                if(!Number.isInteger(f.maxAge)||f.maxAge<1||f.maxAge>3600)invalid();
                return {fileID:f.fileID,maxAge:f.maxAge}
              })})),
              connectContainer:o=>connectPublic(call,o)
            };
            return api
          }
          const sdk={getCloudAPI:plugin=>makeCloud({},false,!!plugin),services:{Gateway:()=>gatewayAPI((k,o)=>unsupported(k,o))},
            getServiceMarketAPI:()=>({invokeService:o=>unsupported("invokeService",o)}),
            getRequestMiddleware:()=>()=>undefined};
          g.__cloudSDK__=g.__cloudSDKMain__=sdk;
        }
        """#
}
#endif
