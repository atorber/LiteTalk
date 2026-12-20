#if canImport(WebKit) && canImport(SwiftUI)
/// Shared by both ends so large, cyclic, executable and prototype-bearing
/// payloads are rejected before structured cloning. Buffers are copied, not
/// transferred out of a caller's storage.
enum MiniGameWorkerSource {
    static let check = #"""
        function validMessage(value){
          const seen=new Set();let left=1048576,nodes=0;
          function check(v,depth){
            if(depth>12||++nodes>4096)return false;
            if(v===null||typeof v==="boolean")return true;
            if(typeof v==="number")return Number.isFinite(v);
            if(typeof v==="string")return (left-=v.length*2)>=0;
            if(!v||typeof v!=="object"||seen.has(v))return false;
            if(v instanceof ArrayBuffer||ArrayBuffer.isView(v))return (left-=(v.buffer||v).byteLength)>=0;
            if(!Array.isArray(v)&&![null,Object.prototype].includes(Object.getPrototypeOf(v)))return false;
            if(Array.isArray(v)&&v.length>4096)return false;
            seen.add(v);
            const ok=Object.keys(v).every(k=>{
              const prop=Object.getOwnPropertyDescriptor(v,k);
              return !["__proto__","constructor","prototype"].includes(k)&&(left-=k.length*2)>=0&&
                prop&&"value" in prop&&check(prop.value,depth+1)
            });
            seen.delete(v);return ok
          }
          return check(value,0)
        }
        """#

    // Only game-facing timers, not host IPC deadlines. Both the page and
    // isolated workers install this scope; it exposes no parent-world API.
    static let timerScope = #"""
        function installGameTimers(scope,initiallyHidden){
          const jobs=new Map(),now=()=>performance.now();
          let serial=0,paused=!!initiallyHidden,closed=false;
          function disarm(job){
            if(job.handle!==null)clearTimeout(job.handle);
            job.handle=null;job.revision++
          }
          function arm(id,job){
            if(paused||closed||job.handle!==null)return;
            const stamp=job.revision;
            job.handle=setTimeout(()=>{
              if(closed||paused||stamp!==job.revision||jobs.get(id)!==job)return;
              job.handle=null;
              if(job.interval){
                job.due=now()+job.interval;
                arm(id,job)
              }else jobs.delete(id);
              job.fn.apply(scope,job.args)
            },Math.max(0,job.due-now()))
          }
          function schedule(fn,ms,repeating,args){
            if(closed)return 0;
            if(typeof fn!=="function")throw new TypeError("timer requires a function");
            const id=++serial,delay=Math.max(repeating?4:0,Math.min(2147483647,Number(ms)||0));
            const job={fn,args,due:now()+delay,interval:repeating?delay:0,handle:null,revision:0};
            jobs.set(id,job);arm(id,job);return id
          }
          function cancel(value){
            const id=Number(value),job=jobs.get(id);
            if(job){disarm(job);jobs.delete(id)}
          }
          scope.setTimeout=(fn,ms,...args)=>schedule(fn,ms,false,args);
          scope.setInterval=(fn,ms,...args)=>schedule(fn,ms,true,args);
          scope.clearInterval=scope.clearTimeout=cancel;
          return {
            visibility(hidden){
              if(closed||hidden===paused)return;
              paused=hidden;
              if(hidden){for(const job of jobs.values())disarm(job);return}
              // One overdue timeout, never a catch-up burst of intervals.
              for(const [id,job] of [...jobs].sort((a,b)=>a[1].due-b[1].due)){
                if(job.interval)job.due=now()+job.interval;
                arm(id,job)
              }
            },
            close(){closed=true;for(const job of jobs.values())disarm(job);jobs.clear()}
          }
        }
        """#

    static let source = #"""
        \#(check)
        function startContext(port,packet,info){
          const {game,update}=environment(info),post=port.postMessage.bind(port);
          const listeners=new Set(),output=packet.role==="shared";
          const worker=Object.create(null);
          let hidden=info.hidden,canvas,scheduled=false,waiting=false,dirty=false;
          worker.onMessage=fn=>{if(typeof fn==="function"&&listeners.size<128)listeners.add(fn)};
          worker.offMessage=fn=>{if(fn)listeners.delete(fn);else listeners.clear()};
          worker.postMessage=value=>{
            if(!validMessage(value))invalid();
            post({op:"message",value})
          };
          game.worker=worker;
          if(output){
            if(!game.wx.createOffscreenCanvas)invalid();
            canvas=game.wx.createOffscreenCanvas({width:packet.width,height:packet.height});
            const ctx=canvas.getContext("2d");
            if(!ctx)invalid();
            function draw(){
              scheduled=false;
              if(!dirty||waiting||hidden)return;
              dirty=false;
              const image=surface({getCanvas:()=>({canvas})});
              if(image){waiting=true;post({op:"picture",image},[image.pixels])}
            }
            function request(){
              if(dirty&&!scheduled&&!waiting&&!hidden){scheduled=true;setTimeout(draw,16)}
            }
            for(const key of ["drawImage","putImageData","fillRect","strokeRect","fill","stroke","clearRect","fillText","strokeText"]){
              const fn=ctx[key];
              if(typeof fn!=="function")continue;
              ctx[key]=function(...args){
                const result=fn.apply(this,args);dirty=true;request();return result
              }
            }
            Object.assign(game.wx,{getSharedCanvas:()=>canvas,onMessage:worker.onMessage,offMessage:worker.offMessage});
            game.sharedCanvas=canvas;
            worker.refresh=request
          }
          evaluate(packet,game);
          port.onmessage=event=>{
            const message=event.data;
            try{
              if(message.op==="message"){
                if(!validMessage(message.value))invalid();
                if(output&&message.width&&message.height){
                  if(canvas.width!==message.width)canvas.width=message.width;
                  if(canvas.height!==message.height)canvas.height=message.height
                }
                for(const fn of Array.from(listeners))fn(message.value)
              }else if(message.op==="frame"&&output){
                waiting=false;worker.refresh()
              }else if(message.op==="visibility"||message.op==="size"){
                if(message.op==="visibility")hidden=message.hidden;
                update(message);if(output)worker.refresh()
              }
            }catch(_){post({op:"fault"})}
          };
          post({op:"ready"})
        }
        """#
}
#endif
