import Foundation
#if canImport(WebKit) && canImport(SwiftUI)
import WebKit

/// The library addresses native media by component id, not by CSS selector.
/// Keep each webview's elements and object URLs independent and never hand
/// the browser an unverified URL for a second network request.
enum MiniProgramPageMedia {
    static func key(event: String, params: [String: Any]) -> String? {
        let live = event.contains("LivePlayer")
        let raw = params[live ? "livePlayerId" : "videoPlayerId"] ?? params["viewId"] ?? params["id"]
        let id = (raw as? String) ?? (raw as? NSNumber)?.stringValue
        guard let id, id.range(of: "^[-_a-zA-Z0-9]{1,96}$", options: .regularExpression) != nil else { return nil }
        return (live ? "live:" : "video:") + id
    }

    // WAWebview's iOS video component only forwards wxfile and network URLs.
    // Resolve this alias here, never create writable filesystem aliases for package data.
    static let packageVideoPrefix = "wxfile://__lt_video__/"

    static func source(_ params: [String: Any]) -> String? {
        for name in ["filePath", "playUrl", "src"] {
            guard let raw = params[name] as? String else { continue }
            guard raw.hasPrefix(packageVideoPrefix) else { return raw }
            let path = String(raw.dropFirst(packageVideoPrefix.count))
            guard !path.hasPrefix("__"), !path.isEmpty, path.utf8.count <= 1024,
                  !path.contains(where: { "\\%:?#".contains($0) || $0.isNewline }),
                  !path.utf8.contains(0), !path.split(separator: "/", omittingEmptySubsequences: false)
                    .contains(where: { $0 == "." || $0 == ".." || $0.isEmpty }) else { return nil }
            return "/" + path
        }
        return nil
    }

    static func mime(_ data: Data) -> String? {
        guard data.count >= 12, data.count <= 20 * 1024 * 1024 else { return nil }
        if data.dropFirst(4).prefix(4).elementsEqual("ftyp".utf8) { return "video/mp4" }
        if data.starts(with: [0x1a, 0x45, 0xdf, 0xa3]) { return "video/webm" }
        return nil
    }

    static let script = #"""
    const live = key.startsWith("live:");
    const id = p[live ? "livePlayerId" : "videoPlayerId"] ?? p.viewId ?? p.id;
    const table = window.__ltPageVideos || (window.__ltPageVideos = new Map());
    const stages = window.__ltPageStages || (window.__ltPageStages = new Map());
    const insert = event.startsWith("insert"), prior = table.get(key), staging = !!stageID;
    let v = prior;
    if (insert ? prior || table.size>=16 || !document.body : !prior) return false;
    if (staging || replacing || event.startsWith("remove")) stages.get(key)?.cancel();
    const dispose=node=>{
        node._ltStream?.stop();
        node._ltStream=null;
        node.pause();
        if(node.srcObject)node.srcObject=null;
        if(node._ltBlob)URL.revokeObjectURL(node._ltBlob);
        node._ltBlob=null;
        node.removeAttribute("src");
        node.remove()
    };
    let stage;
    const number = (n, fallback = 0) => Number.isFinite(Number(n)) ? Number(n) : fallback;
    if (insert || staging) {
        v = document.createElement("video");
        v.playsInline = true;
        v.controls = !live;
        v.style.cssText = prior?.style.cssText || "position:absolute;object-fit:contain;background:black;z-index:1";
        if(prior){
            for(const name of ["muted","volume","loop","controls","hidden","playbackRate","defaultPlaybackRate"])
                v[name]=prior[name]
        }
        v._ltToken = stream;
        const autoplay = "autoplay" in p ? !!p.autoplay : !!prior?.autoplay;
        const publish = (name, detail = {}) => {
            if (table.get(key) !== v || !window.WeixinJSBridge) return;
            const common = {viewId:id,videoPlayerId:id,timeStamp:Date.now(),currentTime:number(v.currentTime),
                            duration:number(v.duration),position:number(v.currentTime)};
            if (live) {
                const event = Object.assign({livePlayerId:id,viewId:id},detail);
                if (["Play","Pause","Ended","FullScreenChange"].includes(name))
                    WeixinJSBridge.subscribeHandler("onLivePlayer"+name,event,pageId);
                const code = {Playing:2004,Ended:2006,Error:-2301,Waiting:2007}[name];
                if (code) WeixinJSBridge.subscribeHandler("onLivePlayerEvent",
                    Object.assign(event,{errCode:code,code,errMsg:detail.errMsg||name}),pageId);
            } else if (name!=="Playing") {
                // WAWebview parses a nested JSON string for Ended. The spelling
                // of SeekCompelete and capital S in FullScreen are intentional.
                if (name==="Ended") common.data=JSON.stringify({viewId:id});
                WeixinJSBridge.subscribeHandler("onVideo"+name,Object.assign(common,detail),pageId);
            }
        };
        for (const [type,name] of Object.entries({play:"Play",playing:"Playing",pause:"Pause",ended:"Ended",
                waiting:"Waiting",timeupdate:"TimeUpdate",seeked:"SeekCompelete"})) {
            v.addEventListener(type, () => publish(name));
        }
        v.addEventListener("loadedmetadata", () => {
            if (table.get(key)!==v) return;
            if (v._ltStart > 0) { v.currentTime = v._ltStart; v._ltStart=0 }
            if(live&&table.get(key)===v){
                WeixinJSBridge.subscribeHandler("onLivePlayerNetStatus",{livePlayerId:id,viewId:id,
                  info:{videoWidth:v.videoWidth,videoHeight:v.videoHeight}},pageId)
            }
            publish("LoadedMetaData", {width:v.videoWidth, height:v.videoHeight});
        });
        v.addEventListener("progress", () => {
            if (v.buffered.length && v.duration>0 && Number.isFinite(v.duration))
                publish("Progress",{buffered:Math.min(100,Math.round(100*v.buffered.end(v.buffered.length-1)/v.duration))})
        });
        v.addEventListener("error", () => publish("Error", {errMsg:"media playback failed"}));
        const full = active => {
            if (active === !!v._ltFull) return;
            v._ltFull=active;
            publish("FullScreenChange",{fullScreen:active,direction:v.videoHeight>v.videoWidth?"vertical":"horizontal"});
        };
        v.addEventListener("webkitbeginfullscreen", () => full(true));
        v.addEventListener("webkitendfullscreen", () => full(false));
        v.addEventListener("fullscreenchange", () => full(document.fullscreenElement===v));
        v._ltPublish=publish;
        if(staging){
            if(stages.size>=16) return false;
            let cancelSetup;
            stage={
                id:stageID, abortWith(fn){cancelSetup=fn},
                cancel(){
                    if(stages.get(key)!==stage)return;
                    stages.delete(key);cancelSetup?.();dispose(v)
                },
                commit(){
                    if(stages.get(key)!==stage || table.get(key)!==prior||v.error){stage.cancel();return false}
                    const resume = seekTime>=0 && prior && !prior.paused && !stopAfterSeek;
                    stages.delete(key);
                    table.set(key,v);
                    if(prior)dispose(prior);
                    v.style.visibility="";
                    v.setAttribute("data-lt-media",key);
                    if(v.readyState>=1)v.dispatchEvent(new Event("loadedmetadata"));
                    if(seekTime>=0){
                        v.currentTime=seekTime;
                        publish("TimeUpdate")
                    }
                    v.autoplay=autoplay&&!v.hidden&&!stopAfterSeek&&(seekTime<0||resume);
                    if(!v.hidden&&(resume||(v.autoplay&&seekTime<0)))v.play().catch(()=>{});
                    return true
                }
            };
            stages.set(key,stage);
            v.style.visibility="hidden";
        }else{
            table.set(key,v);
            v.setAttribute("data-lt-media",key)
        }
        document.body.appendChild(v);
    }
    if (!v) return false;
    if (event.startsWith("remove")) {
        table.delete(key);
        v.parentNode?.querySelectorAll("[data-lt-danmu]").forEach(n=>{if(n.dataset.ltDanmu===key)n.remove()});
        dispose(v);
        return true;
    }
    if (event.startsWith("operate")) {
        const op = String(p.type || p.operationType || "").toLowerCase();
        const val = (Array.isArray(p.data) ? p.data[0] : p.data) ?? p.currentTime;
        switch(op) {
        case "play": case "resume":
            if (!v.src && !v.srcObject) return false;
            await Promise.race([v.play(), new Promise((_,reject)=>setTimeout(reject,8000))]);
            return true;
        case "pause": v.pause(); return true;
        case "stop": v.pause(); v.currentTime = 0; return true;
        case "seek": {
            const time = number(val?.position ?? val, -1);
            if (time < 0 || (!v.src && !v.srcObject)) return false;
            v.currentTime = time;
            return true;
        }
        case "playbackrate": {
            const rate = number(val?.rate ?? val, -1);
            if (rate < 0.5 || rate > 2) return false;
            v.playbackRate = rate;
            return true;
        }
        case "mute": v.muted = typeof val==="boolean"?val:true; return true;
        case "unmute": v.muted = false; return true;
        case "requestfullscreen": case "fullscreen":
            if (v.webkitEnterFullscreen) v.webkitEnterFullscreen();
            else if (v.requestFullscreen) await v.requestFullscreen();
            else return false;
            return true;
        case "senddanmu": {
            const text=typeof val==="string"?val:val?.text;
            if(live||!text||text.length>256||!v.parentNode||v.hidden)return false;
            if(v.parentNode.querySelectorAll("[data-lt-danmu]").length>=40)return false;
            const line=document.createElement("div");
            line.dataset.ltDanmu=key;
            line.textContent=text;
            const color=val?.color || p.data?.[1];
            line.style.cssText="position:absolute;white-space:nowrap;pointer-events:none;overflow:hidden;z-index:2;text-shadow:0 1px 3px black";
            line.style.color=/^#[a-f0-9]{6}$/i.test(color)?color:"white";
            line.style.top=(v.offsetTop+v.offsetHeight*0.2)+"px";
            line.style.left=v.offsetLeft+"px";
            v.parentNode.appendChild(line);
            const animation=line.animate([{transform:"translateX("+v.offsetWidth+"px)"},{transform:"translateX(-100%)"}],{duration:5000});
            animation.onfinish=animation.oncancel=()=>line.remove();
            return true
        }
        case "requestpictureinpicture":case "enterpictureinpicture":
            if(v.readyState<2||v.hidden)return false;
            if(document.pictureInPictureEnabled&&v.requestPictureInPicture)await v.requestPictureInPicture();
            else if(v.webkitSupportsPresentationMode?.("picture-in-picture"))v.webkitSetPresentationMode("picture-in-picture");
            else return false;
            return true;
        case "startcasting":case "showairplaypicker":
            if(!v.webkitShowPlaybackTargetPicker||v.disableRemotePlayback||v.hidden||!navigator.userActivation?.isActive)return false;
            v.webkitShowPlaybackTargetPicker();
            return true;
        case "exitpictureinpicture":
            if(document.pictureInPictureElement===v&&document.exitPictureInPicture)await document.exitPictureInPicture();
            else if(v.webkitPresentationMode==="picture-in-picture"&&v.webkitSetPresentationMode)v.webkitSetPresentationMode("inline");
            else return false;
            return true;
        case "exitfullscreen":
            if (v.webkitExitFullscreen) v.webkitExitFullscreen();
            else if (document.exitFullscreen && document.fullscreenElement === v) await document.exitFullscreen();
            else return false;
            return true;
        default: return false;
        }
    }
    if (p.position) {
        for (const field of ["left","top","width","height"]) {
            if (field in p.position) v.style[field] = number(p.position[field]) + "px";
        }
    }
    if ("zIndex" in p) v.style.zIndex = String(Math.trunc(number(p.zIndex,1)));
    if ("hide" in p) { v.hidden = !!p.hide; if (v.hidden) v.pause(); }
    if ("objectFit" in p) v.style.objectFit = ["fill","cover","contain"].includes(p.objectFit) ? p.objectFit : "contain";
    if ("showBasicControls" in p) v.controls = !!p.showBasicControls;
    if (!staging && "autoplay" in p) v.autoplay = !!p.autoplay && !v.hidden;
    if ("loop" in p) v.loop = !!p.loop;
    if ("muted" in p || "muteAudio" in p) v.muted = !!(p.muted ?? p.muteAudio);
    if (seekTime<0 && "initialTime" in p) v._ltStart = number(p.initialTime);
    if (live && "muteVideo" in p) v.style.opacity = p.muteVideo ? "0" : "1";
    if (replacing) {
        v._ltStream?.stop();
        v._ltStream=null;
        v.pause();
        if(v.srcObject)v.srcObject=null;
        if (v._ltBlob) URL.revokeObjectURL(v._ltBlob);
        v._ltBlob = null;
        if (!bytes) { v.removeAttribute("src"); return true; }
        const decode = value => {
            const raw=atob(value), array=new Uint8Array(raw.length);
            for(let i=0;i<raw.length;i++)array[i]=raw.charCodeAt(i);
            return array;
        };
        if (!stream) {
            v.preload="auto";
            const media=new Blob([decode(bytes)],{type:mime});
            try { v.srcObject=media } catch(_) {}
            if(v.srcObject!==media){
                v._ltBlob=URL.createObjectURL(media);
                v.src=v._ltBlob;
            }
            // Do not release a working video just because a replacement
            // happens to have an MP4 signature. Wait for the decoder.
            if(staging && !await new Promise(resolve=>{
                let done=false;
                const finish=ok=>{
                    if(done)return;done=true;clearTimeout(timeout);
                    v.removeEventListener("loadedmetadata",success);v.removeEventListener("error",fail);resolve(ok)
                };
                const success=()=>finish(true),fail=()=>finish(false),timeout=setTimeout(fail,8000);
                stage.abortWith(fail);
                v.addEventListener("loadedmetadata",success);v.addEventListener("error",fail);
                if(v.error)fail();else if(v.readyState>=1)success()
            })){stage.cancel();return false}
        } else {
            let source,buffer,timer,stopped=false,requesting=false,appended=false,activeMime=mime;
            const stop=()=>{
                stopped=true;clearTimeout(timer);
                v.removeEventListener("timeupdate",pull);
                v.removeEventListener("playing",pull);
                v.removeEventListener("waiting",pull);
            };
            const fail=()=>{
                if(stopped)return;
                stop();
                v._ltPublish("Error",{errMsg:"media stream unavailable"});
                if(source?.readyState==="open"&&!buffer?.updating){try{source.endOfStream("network")}catch(_){}}
            };
            function pull(){
                if(stopped||table.get(key)!==v||!appended||requesting||v.paused||buffer.updating||source.readyState!=="open")return;
                const ranges=buffer.buffered;
                if(ranges.length){
                    if(v.currentTime-ranges.start(0)>45){buffer.remove(ranges.start(0),v.currentTime-20);return}
                    if(ranges.end(ranges.length-1)-v.currentTime>15)return;
                }
                requesting=true;
                WeixinJSBridge.invoke("readMediaFragment",{key,stream},result=>{
                    if(stopped||table.get(key)!==v)return;
                    if(result.errMsg!=="readMediaFragment:ok"){fail();return}
                    if(result.wait){
                        timer=setTimeout(()=>{requesting=false;pull()},1000);
                        return;
                    }
                    requesting=false;
                    try{
                        if(result.ended){stop();source.endOfStream()}
                        else if(result.bytes){
                            if(result.restart){
                                if(result.mime&&result.mime!==activeMime){
                                    if(!Engine.isTypeSupported(result.mime)||!buffer.changeType)throw new Error("incompatible rendition");
                                    buffer.changeType(result.mime);
                                    activeMime=result.mime
                                }
                                const end=buffer.buffered.length?buffer.buffered.end(buffer.buffered.length-1):0;
                                buffer.mode="sequence";
                                buffer.timestampOffset=end
                            }
                            if(result.quality)v._ltQuality=result.quality;
                            buffer.appendBuffer(decode(result.bytes))
                        }
                        else fail()
                    }catch(_){fail()}
                });
            }
            const Engine=window.MediaSource||window.ManagedMediaSource;
            const instance={stop};
            v._ltStream=instance;
            try {
                if(!Engine||!Engine.isTypeSupported(mime))throw new Error("unsupported codecs");
                v.disableRemotePlayback=true;
                v.preload="auto";
                source=new Engine();
                await new Promise((resolve,reject)=>{
                    const timeout=setTimeout(()=>reject(new Error("media setup timeout")),8000);
                    const invalid=()=>{clearTimeout(timeout);reject(new Error("unsupported stream"))};
                    const done=()=>{v.removeEventListener("error",invalid);clearTimeout(timeout);resolve()};
                    stage?.abortWith(invalid);
                    v.addEventListener("error",invalid,{once:true});
                    source.addEventListener("sourceopen",()=>{
                        if(stopped){reject();return}
                        try{
                            buffer=source.addSourceBuffer(mime);
                            if(duration>0)source.duration=duration;
                            if(offset>0){buffer.mode="sequence";buffer.timestampOffset=offset}
                            if(duration>0)v.addEventListener("seeking",()=>{
                                const time=v.currentTime;
                                if(table.get(key)!==v||stages.has(key)||!Number.isFinite(time)||time<0||time>=duration)return;
                                for(let i=0;i<v.buffered.length;i++){
                                    if(time>=v.buffered.start(i)-0.06 && time<=v.buffered.end(i)+0.06)return
                                }
                                WeixinJSBridge.invoke(live?"operateLivePlayer":"operateVideoPlayer",
                                    {type:"seek",data:[time],fromStream:stream,viewId:id},r=>{
                                      if(!r.errMsg?.endsWith(":ok")&&table.get(key)===v)publish("Error",{errMsg:"seek unavailable"})
                                    })
                            });
                            buffer.addEventListener("error",()=>{if(appended)fail();else reject()});
                            buffer.addEventListener("updateend",()=>{
                                if(stopped)return;
                                if(!appended){
                                    if(!buffer.buffered.length){invalid();return}
                                    appended=true;done()
                                }
                                pull()
                            });
                            v.addEventListener("timeupdate",pull);
                            v.addEventListener("playing",pull);
                            v.addEventListener("waiting",pull);
                            buffer.appendBuffer(decode(bytes));
                        }catch(e){reject(e)}
                    },{once:true});
                    // wxapp/custom scheme pages have an opaque origin. Prefer
                    // attaching the media object directly over blob:null URLs.
                    try {v.srcObject=source}catch(_){}
                    if(v.srcObject!==source){
                        v._ltBlob=URL.createObjectURL(source);
                        v.src=v._ltBlob;
                    }
                });
                if(stopped||v._ltStream!==instance){stage?.cancel();return false}
            }catch(_){
                stop();
                if(stage){stage.cancel();return false}
                if(v._ltStream===instance){
                    v._ltStream=null;
                    if(v._ltBlob)URL.revokeObjectURL(v._ltBlob);v._ltBlob=null;if(v.srcObject)v.srcObject=null;v.removeAttribute("src");
                    if(event.startsWith("insert")){table.delete(key);v.remove()}
                }
                return false;
            }
        }
    }
    return true;
    """#

    @MainActor
    static func snapshot(webView:WKWebView,key:String,compressed:Bool) async -> Data? {
        let script = """
        const video=window.__ltPageVideos?.get(key);
        if(!video||!video.isConnected||video.hidden||video.readyState<2||!video.videoWidth||!video.videoHeight)return "";
        const scale=Math.min(1,(compressed?1280:2880)/Math.max(video.videoWidth,video.videoHeight));
        const c=document.createElement("canvas");
        c.width=Math.max(1,Math.round(video.videoWidth*scale));c.height=Math.max(1,Math.round(video.videoHeight*scale));
        c.getContext("2d").drawImage(video,0,0,c.width,c.height);
        return c.toDataURL(compressed?"image/jpeg":"image/png",0.8).split(",")[1]
        """
        guard let raw=try? await webView.callAsyncJavaScript(script,arguments:["key":key,"compressed":compressed],
            in:nil,contentWorld:.page) as? String, !raw.isEmpty,raw.utf8.count<=27000000,
            let data=Data(base64Encoded:raw),let type=MiniProgramImageCodec.mime(data),
            type=="image/png" || type=="image/jpeg" else { return nil }
        return data
    }

    /// Do not replace the decoder (or re-fetch anything) for a seek the
    /// browser can satisfy locally. Stop always silences the old player first.
    @MainActor
    static func transport(_ webView:WKWebView, key:String,token:String,target:Double?,stop:Bool) async
        -> (position:Double,handled:Bool)? {
        let raw = try? await webView.callAsyncJavaScript("""
            const v=window.__ltPageVideos?.get(key);
            if(!v||v._ltToken!==token)return null;
            if(stop){v.autoplay=false;v.pause()}
            if(target>=0){
              for(let i=0;i<v.buffered.length;i++){
                // MPEG-TS timestamps can start one AAC frame after zero.
                if(target>=v.buffered.start(i)-0.06&&target<v.buffered.end(i)){
                  v.currentTime=Math.max(target,v.buffered.start(i));
                  return {position:target,handled:true}
                }
              }
            }
            return {position:v.currentTime,handled:false}
            """,arguments:["key":key,"token":token,"target":target ?? -1,"stop":stop],in:nil,contentWorld:.page)
        guard let response=raw as? [String:Any],let time=response["position"] as? Double,time.isFinite,time>=0 else {return nil}
        return (time,response["handled"] as? Bool == true)
    }

    @MainActor
    static func run(
        webView: WKWebView, pageId: Int, event: String, params: [String: Any], data: Data?,
        stream: MiniProgramHLS? = nil, seek: Double? = nil, stopAfterSeek: Bool = false,
        commit: @MainActor () -> Bool = { true }
    ) async -> Bool {
        guard let key = key(event:event,params:params) else {return false}
        let src = source(params)
        let mime = stream?.mime ?? data.flatMap(mime(_:))
        let replace = seek != nil || ((event.hasPrefix("insert") || event.hasPrefix("update")) && src != nil)
        if replace && src?.isEmpty != true && (mime == nil || data?.isEmpty != false) {return false}
        let token = replace && data != nil ? UUID().uuidString : ""
        let args: [String:Any] = [
            "pageId":pageId, "key":key, "event":event,"p":params,"replacing":replace,
            "stream":stream?.token ?? "", "mime":mime ?? "", "bytes":data?.base64EncodedString() ?? "",
            "stageID":token, "seekTime":seek ?? -1, "stopAfterSeek":stopAfterSeek,
            "duration":stream?.duration ?? -1, "offset":stream?.startOffset ?? 0
        ]
        let result = try? await webView.callAsyncJavaScript(script,arguments:args,in:nil,contentWorld:.page)
        let ready = result as? Bool == true
        guard !token.isEmpty else { return ready }
        let approved = ready && !Task.isCancelled && commit()
        let active = try? await webView.callAsyncJavaScript("""
            const s=window.__ltPageStages?.get(key);
            if (!s||s.id!==token)return false;
            if(!approved){s.cancel();return false}
            return s.commit()
            """,arguments:["key":key,"token":token,"approved":approved],in:nil,contentWorld:.page)
        return approved && active as? Bool == true
    }
}
#endif
