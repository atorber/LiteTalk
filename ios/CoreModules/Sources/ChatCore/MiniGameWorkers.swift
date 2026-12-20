#if canImport(WebKit) && canImport(SwiftUI)
/// Worker scripts and the optional open-data entry can only come from native
/// resource domains. No DOM, JSAPI, account, cloud or social-data access.
enum MiniGameWorkers {
    static let source = #"""
        const contexts=new Set();
        const workerFiles=resources.find(r=>r.role==="worker");
        const openData=resources.find(r=>r.role==="shared");
        let openContext=null,interruptedWorker=null;
        function deliverWorkerLoss(){
          const notify=interruptedWorker;
          interruptedWorker=null;
          notify?.()
        }
        function spawnContext(resource,entry,canvas){
          if(stopped||hidden||!has(resource.sources,entry))unavailable(-2);
          const handlers={Message:new Set(),Error:new Set(),ProcessKilled:new Set()};
          let handle,port,url,timer,live=true,ready=false,pending=0;
          const api=Object.create(null);
          const instance={stop,update:message=>{if(live)port.postMessage(message)}};
          function cleanup(){
            clearTimeout(timer);
            if(url){URL.revokeObjectURL(url);url=null}
          }
          function clearHandlers(){
            for(const set of Object.values(handlers))set.clear()
          }
          function notifyLoss(){
            if(!stopped){
              send(handlers.Error,{errMsg:"worker:fail isolated execution"});
              for(const fn of handlers.ProcessKilled){
                try{fn()}catch(e){report(e)}
              }
            }
            clearHandlers()
          }
          function stop(fault=false){
            if(!live){
              if(!fault&&interruptedWorker===notifyLoss){interruptedWorker=null;clearHandlers()}
              return
            }
            live=false;contexts.delete(instance);cleanup();handle?.terminate();port?.close();
            if(openContext===api)openContext=null;
            if(!fault||canvas||stopped){clearHandlers();return}
            // The handle is already dead. Only the single worker can be
            // replaced by game code, and only after it can use APIs again.
            if(hidden)interruptedWorker=notifyLoss;
            else notifyLoss()
          }
          function dimensions(){
            if(!canvas)return {};
            const w=width.get.call(canvas),h=height.get.call(canvas);
            if(!(w>0&&h>0&&w<=4096&&h<=4096&&w*h<=4194304))unavailable(-4);
            return {width:w,height:h}
          }
          api.postMessage=value=>{
            if(!live||stopped||hidden||!validMessage(value)||(!ready&&pending>=64))unavailable(-6);
            if(!ready)pending++;
            port.postMessage({op:"message",value,...dimensions()})
          };
          if(canvas)api.canvas=canvas;
          else{
            for(const [name,list] of Object.entries(handlers)){
              api["on"+name]=fn=>add(list,fn);
              api["off"+name]=fn=>remove(list,fn)
            }
            api.onProcessKilled=fn=>{
              if(!live)return;
              handlers.ProcessKilled.clear();
              add(handlers.ProcessKilled,fn)
            };
            api.terminate=()=>stop()
          }
          function receive(message){
            if(!live||stopped)return;
            if(message.op==="ready"){ready=true;cleanup();return}
            if(message.op==="fault"){stop(true);return}
            if(message.op==="message"&&!canvas&&validMessage(message.value)){
              if(!hidden)send(handlers.Message,message.value);
              return
            }
            if(message.op==="picture"&&canvas){
              const {w,h,pixels}=message.image;
              if(!hidden&&w===width.get.call(canvas)&&h===height.get.call(canvas)&&
                 w*h<=4194304&&pixels?.byteLength===w*h*4){
                canvas.getContext("2d").putImageData(new ImageData(new Uint8ClampedArray(pixels),w,h),0,0)
              }
              port.postMessage({op:"frame"})
            }
          }
          try{
            const packet={...resource,entry,...dimensions()};
            url=URL.createObjectURL(new Blob(["(",pluginWorker.toString(),")()"],{type:"text/javascript"}));
            handle=new Worker(url);
            const link=new MessageChannel();port=link.port1;
            port.onmessage=e=>{try{receive(e.data)}catch(_){stop(true)}};
            port.onmessageerror=()=>stop(true);
            handle.onerror=e=>{e.preventDefault();stop(true)};
            contexts.add(instance);
            timer=setTimeout(()=>stop(true),2500);
            handle.postMessage({packet,info:dependencies.workerInfo()},[link.port2]);
            return api
          }catch(_){stop();unavailable(-2)}
        }
        if(workerFiles&&typeof host.Worker==="function")wx.createWorker=(path,options={})=>{
          if(typeof path!=="string"||options?.useExperimentalWorker||contexts.size-(openContext?1:0)>=1)
            unavailable(-2);
          const key=path.startsWith("./")?path.slice(2):path;
          if(!key.startsWith(workerFiles.root)||canonical(key)!==key)unavailable(-2);
          return spawnContext(workerFiles,key.slice(workerFiles.root.length))
        };
        if(openData&&typeof host.Worker==="function"&&typeof host.OffscreenCanvas==="function"){
          wx.getOpenDataContext=()=>{
            if(!openContext)openContext=spawnContext(openData,openData.entry,createCanvas(true));
            return openContext
          };
          wx.getSharedCanvas=()=>wx.getOpenDataContext().canvas
        }
        """#
}
#endif
