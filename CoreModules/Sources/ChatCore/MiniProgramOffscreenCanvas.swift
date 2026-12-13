import CoreGraphics
import Foundation
import ImageIO
import JavaScriptCore

/// A GL bitmap already has a lossless representation. Pass that through to
/// the DOM instead of compressing the same pixels a second time on each frame.
struct MiniProgramCanvasFrame: @unchecked Sendable {
    let image: CGImage
    var png: Data?
}

/// One pool per JS context. A JS-owned handle outlives neither its VM nor
/// its canvas; the pool has only weak references and never crosses queues.
private final class MiniProgramBitmapPool {
    struct WeakHandle { weak var handle: MiniProgramBitmap? }
    var handles: [Int: WeakHandle] = [:]
    private var next = 0
    let read: MiniProgramServiceRuntime.ReadPackageDataSync?

    let graphics: MiniProgramWebGL
    init(read: MiniProgramServiceRuntime.ReadPackageDataSync?, graphics: MiniProgramWebGL) {
        self.read = read
        self.graphics = graphics
    }

    func create() -> MiniProgramBitmap? {
        handles = handles.filter { $0.value.handle != nil }
        guard handles.count < 128 else { return nil }
        next += 1
        let item = MiniProgramBitmap(id: next, pool: self)
        handles[next] = WeakHandle(handle: item)
        return item
    }

    func allows(_ id: Int, _ w: Int, _ h: Int) -> Bool {
        guard (1...4096).contains(w), (1...4096).contains(h), w * h <= 8_388_608 else { return false }
        let used = handles.reduce(0) { $0 + ($1.key == id ? 0 : $1.value.handle?.pixels ?? 0) }
        return used + w * h <= 16_777_216
    }
}

@objc private protocol MiniProgramBitmapExports: JSExport {
    var identifier: Int { get }
    func perform(_ json: String) -> String?
}

private final class MiniProgramBitmap: NSObject, MiniProgramBitmapExports {
    let identifier: Int
    let pool: MiniProgramBitmapPool
    private let manager = MiniProgramCanvasManager()
    private var image: CGImage?
    private(set) var png: Data?
    private(set) var pixels = 0

    init(id: Int, pool: MiniProgramBitmapPool) {
        self.identifier = id
        self.pool = pool
    }

    deinit { pool.graphics.release(identifier) }

    func frame() -> CGImage? { image ?? manager.snapshot("surface") }

    func perform(_ json: String) -> String? {
        guard json.utf8.count <= 46_000_000,
            let p = try? JSONSerialization.jsonObject(with: Data(json.utf8)) as? [String: Any],
            let op = p["op"] as? String
        else { return nil }
        let x = p["x"] as? Int ?? 0
        let y = p["y"] as? Int ?? 0
        let w = p["w"] as? Int ?? 0
        let h = p["h"] as? Int ?? 0
        if ["size","glSize","release","image","glFrame","draw","put"].contains(op) { png = nil }
        switch op {
        case "size":
            guard pool.allows(identifier, w, h), manager.insertCanvas(id: "surface", width: w, height: h, scale: 1)
            else { return nil }
            pixels = w * h
            image = nil
        case "glSize":
            guard (0...4096).contains(w), (0...4096).contains(h),
                  pool.allows(identifier,max(1,w),max(1,h)) else { return nil }
            manager.teardown()
            image = nil
            pixels = w * h
        case "texturePixels":
            guard let frame = frame() else { return nil }
            let raster = MiniProgramCanvasManager()
            guard raster.insertCanvas(id:"transfer",width:frame.width,height:frame.height,scale:1),
                  raster.replacePixels(id:"transfer",image:frame),
                  let rgba = raster.getImageData(id:"transfer",x:0,y:0,width:frame.width,height:frame.height) else { return nil }
            return #"{"w":\#(frame.width),"h":\#(frame.height),"bytes":"\#(Data(rgba).base64EncodedString())"}"#
        case "release":
            pool.graphics.release(identifier)
            manager.teardown()
            pixels = 0
            image = nil
        case "draw":
            guard let actions = p["actions"] as? [[String: Any]], actions.count <= 20_000,
                manager.drawCanvas(
                    id: "surface", actions: actions, reserve: true,
                    imageResolver: { token in
                        guard let key = Int(token), let other = self.pool.handles[key]?.handle else { return nil }
                        return other.image ?? other.manager.snapshot("surface")
                    })
            else { return nil }
        case "get":
            guard let rgba = manager.getImageData(id: "surface", x: x, y: y, width: w, height: h) else { return nil }
            return Data(rgba).base64EncodedString()
        case "put":
            guard let b64 = p["data"] as? String, let data = Data(base64Encoded: b64),
                manager.putImageData(id: "surface", x: x, y: y, width: w, height: h, data: Array(data))
            else { return nil }
        case "export":
            let jpeg = p["jpeg"] as? Bool == true
            guard
                let data = manager.exportToImageData(
                    id: "surface", fileType: jpeg ? "jpeg" : "png", quality: p["quality"] as? Double ?? 0.92)
            else { return nil }
            return (jpeg ? "data:image/jpeg;base64," : "data:image/png;base64,") + data.base64EncodedString()
        case "image", "glFrame":
            image = nil
            pixels = 0
            guard let src = p["src"] as? String, !src.isEmpty else { return nil }
            let data: Data?
            if src.hasPrefix("data:image/"), let cut = src.range(of: ";base64,") {
                data = Data(base64Encoded: String(src[cut.upperBound...]))
            } else {
                guard src.utf8.count < 4096, !src.contains("\0"), !src.contains("\\"),
                    !src.split(separator: "/").contains(".."), !src.hasPrefix("//"),
                    !src.contains(":") || src.hasPrefix("wxfile://")
                else { return nil }
                data = pool.read?(src.hasPrefix("/") || src.hasPrefix("wxfile://") ? src : "/" + src)
            }
            guard let data, data.count <= (op == "glFrame" ? 34_000_000 : 20 * 1024 * 1024),
                let source = CGImageSourceCreateWithData(data as CFData, nil),
                let info = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
                let width = info[kCGImagePropertyPixelWidth] as? Int,
                let height = info[kCGImagePropertyPixelHeight] as? Int, pool.allows(identifier, width, height),
                let loaded = CGImageSourceCreateImageAtIndex(source, 0, nil)
            else { return nil }
            if op == "glFrame" {
                guard src.hasPrefix("data:image/png;base64,"), data.starts(with:[137,80,78,71,13,10,26,10]) else { return nil }
                png = data
            }
            pixels = width * height
            image = loaded
            return "[\(width),\(height)]"
        default: return nil
        }
        return "ok"
    }
}

enum MiniProgramOffscreenCanvas {
    static func install(
        in context: JSContext, read: MiniProgramServiceRuntime.ReadPackageDataSync?, graphics: MiniProgramWebGL,
        display: @escaping (String, MiniProgramCanvasFrame) -> Void
    ) -> JSValue? {
        let pool = MiniProgramBitmapPool(read: read, graphics: graphics)
        let gpu: @convention(block) (String) -> String? = { graphics.request($0) }
        context.setObject(gpu, forKeyedSubscript: "__ltGPU" as NSString)
        let make: @convention(block) () -> NSObject? = { pool.create() }
        let present: @convention(block) (Int, String) -> Void = { id, token in
            if let item = pool.handles[id]?.handle, let image = item.frame() {
                display(token, MiniProgramCanvasFrame(image:image,png:item.png))
            }
        }
        context.setObject(make, forKeyedSubscript: "__ltMakeBitmap" as NSString)
        context.setObject(present, forKeyedSubscript: "__ltPresentBitmap" as NSString)
        let control = context.evaluateScript(source.replacingOccurrences(of:"/*GL_FACTORY*/",with:MiniProgramWebGL.client))
        context.globalObject.deleteProperty("__ltGPU")
        context.globalObject.deleteProperty("__ltMakeBitmap")
        context.globalObject.deleteProperty("__ltPresentBitmap")
        return control
    }

    private static let source = #"""
        (function(g,host,make,decode,encode,measure,fetchImage,present,makeGL){
          const linked=new Map(), targets=new WeakMap();
          function allocate(){const h=make();if(!h)throw new RangeError("canvas resource limit");return h}
          function perform(h,p){
            const result=h.perform(JSON.stringify(p));
            if(result==null)throw new Error("invalid or unsupported canvas operation: "+p.op);
            if(["draw","put","size","glSize"].includes(p.op))schedule(h);
            return result
          }
          function schedule(h){
            const target=targets.get(h);
            if(target&&!target.pending){
              target.pending=true;
              setTimeout(()=>{
                target.pending=false;
                if(targets.get(h)===target){
                  target.canvas._syncGL();
                  present(h.identifier,target.token)
                }
              },16)
            }
          }
          function pixels(item){
            if(item._syncGL)item._syncGL();
            return JSON.parse(perform(item._h,{op:"texturePixels"}))
          }
          function dimension(x){x=Math.trunc(+x);if(!(x>=1&&x<=4096))throw new RangeError("invalid canvas size");return x}
          function checked(w,h){if(w*h>8388608)throw new RangeError("canvas too large")}
          class ImageData {
            constructor(data,w,h){
              if(typeof data==="number"){h=w;w=data;data=null}
              this.width=dimension(w);
              this.height=dimension(h===undefined&&data?data.length/(4*this.width):h);
              checked(this.width,this.height);
              const size=this.width*this.height*4;
              if(data&&data.length!==size)throw new RangeError("invalid pixel count");
              this.data=data instanceof Uint8ClampedArray?data:new Uint8ClampedArray(data||size);
            }
          }
          class Image {
            constructor(){this._h=allocate();this.__id=this._h.identifier;this._src="";this.width=this.height=0;this.complete=false}
            get src(){return this.getSrc()}
            set src(value){this.setSrc(value)}
            getSrc(){return this._src}
            getReferrerPolicy(){return this._policy||""}
            setReferrerPolicy(value){this._policy=String(value)}
            setSrc(v){
              this._src=String(v);this.complete=false;
              this.width=this.height=this.naturalWidth=this.naturalHeight=0;
              const version=this._version=(this._version||0)+1;
              const finish=src=>{
                if(version!==this._version)return;
                try{
                  const size=JSON.parse(perform(this._h,{op:"image",src}));
                  this.width=this.naturalWidth=size[0];this.height=this.naturalHeight=size[1];this.complete=true
                }catch(e){this.complete=false}
                setTimeout(()=>{if(version===this._version){const cb=this.complete?this.onload:this.onerror;
                  if(typeof cb==="function")cb.call(this,this.complete?{}:{errMsg:"image unavailable"})}},0)
              };
              if(/^https?:\/\//i.test(this._src)){
                perform(this._h,{op:"release"});
                if(!fetchImage(this._src,b64=>finish(b64?"data:image/unknown;base64,"+b64:"")))finish("")
              }else finish(this._src)
            }
            dispose(){this._version=(this._version||0)+1;perform(this._h,{op:"release"});this.complete=false}
            close(){this.dispose()}
          }
          // The desktop branch supplies a Blob or a typed-array snapshot rather
          // than an Image. Both resolve into the very same session-scoped pool.
          class ImageBlob {
            constructor(parts=[]){
              const bytes=[];let count=0;
              for(const part of parts){
                const view=ArrayBuffer.isView(part)?new Uint8Array(part.buffer,part.byteOffset,part.byteLength):new Uint8Array(part);
                count+=view.byteLength;if(count>20971520)throw new RangeError("image too large");
                for(let n=0;n<view.length;n+=16384)bytes.push(String.fromCharCode(...view.subarray(n,n+16384)))
              }
              this._src="data:image/unknown;base64,"+encode(bytes.join(""));this.size=count
            }
          }
          host.Blob=ImageBlob;
          host.fetchAsBlob=function(src){return new Promise((resolve,reject)=>{
            if(!fetchImage(String(src),data=>{
              if(!data)return reject(new Error("image unavailable"));
              const blob=Object.create(ImageBlob.prototype);blob._src="data:image/unknown;base64,"+data;resolve(blob)
            }))reject(new Error("image unavailable"))
          })};
          g.createImageBitmap=function(blob){return new Promise((resolve,reject)=>{
            if(!(blob instanceof ImageBlob))return reject(new TypeError("invalid image source"));
            const image=new Image();image.onload=()=>resolve(image);image.onerror=()=>reject(new Error("image unavailable"));
            image.src=blob._src
          })};
          const cmd=(method,...data)=>({method,data});
          const transform=()=>[1,0,0,1,0,0];
          const defaults=()=>({fillStyle:"#000",strokeStyle:"#000",lineWidth:1,lineCap:"butt",lineJoin:"miter",globalAlpha:1,
            font:"10px sans-serif",textAlign:"start",textBaseline:"alphabetic",lineDashOffset:0,miterLimit:10,
            imageSmoothingEnabled:true,globalCompositeOperation:"source-over",shadowColor:"transparent",
            shadowOffsetX:0,shadowOffsetY:0,shadowBlur:0,_dash:[],_matrix:transform(),_clip:[]});
          class Path2D {
            constructor(other){this._path=other&&other._path?other._path.slice():[]}
            _append(commands){
              if(this._path.length+commands.length>16000)throw new RangeError("path too large");
              this._path.push(...commands)
            }
            addPath(other,matrix){
              if(!other||!Array.isArray(other._path))throw new TypeError("invalid path");
              if(!matrix)return this._append(other._path);
              const {a=1,b=0,c=0,d=1,e=0,f=0}=matrix;
              if(![a,b,c,d,e,f].every(Number.isFinite))throw new TypeError("invalid transform");
              this._append([cmd("save"),cmd("transform",a,b,c,d,e,f),...other._path,cmd("restore")])
            }
          }
          const styleData=v=>v&&v.stops?[v.points.length===4?"linear":"radial",v.points,v.stops]:
            v&&v.pattern?["pattern",v.pattern,v.repetition]:[v];
          class Context extends Path2D {
            constructor(canvas){super();this.canvas=canvas;this._h=canvas._h;this._reset()}
            _reset(){Object.assign(this,defaults());this._stack=[];this.beginPath()}
            save(){if(this._stack.length>=256)throw new RangeError("canvas stack full");
              const state={};for(const key of Object.keys(defaults()))state[key]=this[key];this._stack.push(state)}
            restore(){if(this._stack.length)Object.assign(this,this._stack.pop())}
            beginPath(){this._path=[];this._pathMatrix=null}
            // Current-path vertices capture the transform at creation. Standalone
            // Path2D vertices instead inherit the transform at fill/stroke time.
            _pathCommands(p){
              if(p&&p._path)return p._path;
              return this._path.length?[...this._path,cmd("setTransform",...this._matrix)]:[]
            }
            clip(p,rule){
              const path=this._pathCommands(p);
              if(this._clip.length+path.length+3>16000)throw new RangeError("clip too large");
              this._clip=this._clip.concat(cmd("setTransform",...this._matrix),cmd("beginPath"),path,cmd("clip",typeof p==="string"?p:rule))
            }
            fill(p,rule){this._paint([cmd("beginPath"),...this._pathCommands(p),cmd("fill",typeof p==="string"?p:rule)])}
            stroke(p){this._paint([cmd("beginPath"),...this._pathCommands(p),cmd("stroke")])}
            setLineDash(a){const d=Array.from(a,Number);this._dash=d.length%2?d.concat(d):d}
            getLineDash(){return this._dash.slice()}
            translate(x,y){this.transform(1,0,0,1,x,y)}
            scale(x,y){this.transform(x,0,0,y,0,0)}
            rotate(t){this.transform(Math.cos(t),Math.sin(t),-Math.sin(t),Math.cos(t),0,0)}
            resetTransform(){this._matrix=transform()}
            setTransform(...m){if(m.length===1){let {a=1,b=0,c=0,d=1,e=0,f=0}=m[0];m=[a,b,c,d,e,f]}
              if(!m.length)m=transform();if(m.length===6&&m.every(Number.isFinite))this._matrix=m}
            getTransform(){const [a,b,c,d,e,f]=this._matrix;return {a,b,c,d,e,f}}
            transform(a,b,c,d,e,f){const [A,B,C,D,E,F]=this._matrix;
              this.setTransform(A*a+C*b,B*a+D*b,A*c+C*d,B*c+D*d,A*e+C*f+E,B*e+D*f+F)}
            measureText(s){return {width:measure(String(s),String(this.font))}}
            fillText(s,x,y,maxWidth){this._paint([cmd("fillText",String(s),x,y,maxWidth)])}
            strokeText(s,x,y,maxWidth){this._paint([cmd("strokeText",String(s),x,y,maxWidth)])}
            createLinearGradient(...points){
              if(![4,6].includes(points.length)||!points.every(Number.isFinite))throw new TypeError("invalid gradient");
              return {points,stops:[],addColorStop(offset,color){
                if(!(offset>=0&&offset<=1)||this.stops.length>=256)throw new RangeError("invalid color stop");
                this.stops.push([+offset,String(color)]);this.stops.sort((a,b)=>a[0]-b[0])}}
            }
            createRadialGradient(...points){
              if(points.length!==6||points[2]<0||points[5]<0)throw new RangeError("invalid gradient radius");
              return this.createLinearGradient(...points)
            }
            createPattern(image,repetition){
              if(image?._syncGL)image._syncGL();
              const id=image&&(image.__id||image._innerId);
              repetition=repetition||"repeat";
              if(!id||!["repeat","repeat-x","repeat-y","no-repeat"].includes(repetition))throw new TypeError("invalid pattern");
              return {image,pattern:String(id),repetition}
            }
            _paint(list){
              if(!this.canvas.width||!this.canvas.height)return;
              const actions=[cmd("setFillStyle",...styleData(this.fillStyle)),cmd("setStrokeStyle",...styleData(this.strokeStyle)),
                cmd("setGlobalAlpha",this.globalAlpha),cmd("setGlobalCompositeOperation",this.globalCompositeOperation),
                cmd("setImageSmoothingEnabled",this.imageSmoothingEnabled),cmd("setMiterLimit",this.miterLimit),
                cmd("setLineWidth",this.lineWidth),cmd("setFont",this.font),cmd("setTextAlign",this.textAlign),
                cmd("setTextBaseline",this.textBaseline),cmd("setLineCap",this.lineCap),cmd("setLineJoin",this.lineJoin),
                cmd("setLineDash",this._dash,this.lineDashOffset)];
              if(this.shadowColor!=="transparent")
                actions.push(cmd("setShadow",this.shadowOffsetX,this.shadowOffsetY,this.shadowBlur,this.shadowColor));
              perform(this._h,{op:"draw",actions:actions.concat(this._clip,cmd("setTransform",...this._matrix),list)})
            }
            drawImage(image,...args){
              if(image?._syncGL)image._syncGL();
              const id=image&&(image.__id||image._innerId);
              if(!id||![2,4,8].includes(args.length))throw new TypeError("invalid image");
              this._paint([cmd("drawImage",String(id),...args)])
            }
            createImageData(w,h){return typeof w==="object"?new ImageData(w.width,w.height):new ImageData(w,h)}
            getImageData(x,y,w,h){
              w=dimension(w);h=dimension(h);x=Math.trunc(x);y=Math.trunc(y);
              const result=new ImageData(w,h), left=Math.max(0,x),top=Math.max(0,y),
                  width=Math.min(this.canvas.width,x+w)-left,height=Math.min(this.canvas.height,y+h)-top;
              if(width<=0||height<=0)return result;
              const raw=decode(perform(this._h,{op:"get",x:left,y:top,w:width,h:height}));
              for(let j=0;j<height;j++)for(let i=0;i<width*4;i++)
                result.data[((top-y+j)*w+(left-x))*4+i]=raw.charCodeAt(j*width*4+i);
              return result
            }
            putImageData(image,x,y,dirtyX=0,dirtyY=0,dirtyWidth=image.width,dirtyHeight=image.height){
              const w=dimension(image.width),h=dimension(image.height);checked(w,h);
              if(!image.data||image.data.length!==w*h*4)throw new TypeError("invalid image data");
              x=Math.trunc(x);y=Math.trunc(y);
              const l=Math.max(0,-x,Math.trunc(dirtyX)),t=Math.max(0,-y,Math.trunc(dirtyY)),
                width=Math.min(w,this.canvas.width-x,Math.trunc(dirtyX+dirtyWidth))-l,
                height=Math.min(h,this.canvas.height-y,Math.trunc(dirtyY+dirtyHeight))-t;
              if(width<=0||height<=0)return;
              let raw=[];
              for(let j=0;j<height;j++){let a=((t+j)*w+l)*4,end=a+width*4;
                for(;a<end;a+=8192)raw.push(String.fromCharCode.apply(null,image.data.subarray(a,Math.min(a+8192,end))))}
              perform(this._h,{op:"put",x:x+l,y:y+t,w:width,h:height,data:encode(raw.join(""))})
            }
          }
          for(const name of ["closePath","moveTo","lineTo","rect","arc","arcTo","ellipse","quadraticCurveTo","bezierCurveTo"])
            Path2D.prototype[name]=function(...d){
              if(((name==="arc"||name==="ellipse")&&d[2]<0)||(name==="ellipse"&&d[3]<0)||(name==="arcTo"&&d[4]<0))
                throw new RangeError("negative radius");
              if(this._matrix&&this._pathMatrix!==this._matrix){
                this._append([cmd("setTransform",...this._matrix)]);this._pathMatrix=this._matrix
              }
              this._append([cmd(name,...d)])
            };
          for(const name of ["fillRect","clearRect","strokeRect"])
            Context.prototype[name]=function(...d){this._paint([cmd(name,...d)])};
          class Canvas {
            constructor(w=1,h=1){this._h=allocate();this.__id=this._h.identifier;this._resize(w,h)}
            // WAService creates a zero-area measurement context before drawing
            // its first legacy command. It needs text metrics, not a bitmap.
            _resize(w,h){
              w=+w===0?0:dimension(w);h=+h===0?0:dimension(h);checked(w,h);
              if(this._disposed)throw new Error("disposed canvas");
              if(this._gpu){
                perform(this._h,{op:"glSize",w,h});
                this._gpu.resize(w,h)
              }else perform(this._h,w&&h?{op:"size",w,h}:{op:"release"});
              this._w=w;this._height=h;if(this._ctx)this._ctx._reset()
            }
            get width(){return this._w}set width(v){this._resize(v,this._height)}
            get height(){return this._height}set height(v){this._resize(this._w,v)}
            getContext(type,options){
              if(this._disposed)return null;
              if(type==="experimental-webgl")type="webgl";
              if(this._gpu)return type===this._gpu.type?this._gpu.gl:null;
              if(type==="2d"&&!this._glOnly)return this._ctx||(this._ctx=new Context(this));
              if(this._ctx||!["webgl","webgl2"].includes(type))return null;
              const gpu=makeGL(this,type,options,()=>schedule(this._h),pixels);
              if(!gpu)return null;
              this._gpu=gpu;
              perform(this._h,{op:"glSize",w:this.width,h:this.height});
              return gpu.gl
            }
            addEventListener(name,fn,options){
              if(!["webglcontextlost","webglcontextrestored"].includes(name)||typeof fn!=="function"||this._disposed)return;
              const events=this._listeners??(this._listeners=new Map());
              if(!events.has(name))events.set(name,new Map());
              const handlers=events.get(name);
              if(!handlers.has(fn)&&handlers.size<64)handlers.set(fn,!!options?.once)
            }
            removeEventListener(name,fn){this._listeners?.get(name)?.delete(fn)}
            _contextEvent(type){
              const event={type,target:this,currentTarget:this,cancelable:type==="webglcontextlost",defaultPrevented:false,
                statusMessage:"",preventDefault(){if(this.cancelable)this.defaultPrevented=true}};
              const handlers=this._listeners?.get(type);
              for(const [fn,once] of Array.from(handlers||[])){
                if(!handlers.has(fn))continue;
                if(once)handlers.delete(fn);
                try{fn.call(this,event)}catch(_){}
              }
              try{this["on"+type]?.call(this,event)}catch(_){}
              return event.defaultPrevented
            }
            _syncGL(){
              if(this._gpu&&this.width&&this.height&&!this._disposed){
                const data=this._gpu.sync();
                if(data)perform(this._h,{op:"glFrame",src:data})
              }
            }
            toDataURL(type,quality){
              if(!this.width||!this.height||this._disposed)return "data:,";
              if(this._gpu)return this._gpu.export(type,quality);
              return perform(this._h,{op:"export",jpeg:type==="image/jpeg"||type==="image/jpg",quality:quality})
            }
            dispose(){this._disposed=true;this._listeners?.clear();this._gpu?.close();perform(this._h,{op:"release"})}
          }
          g.OffscreenCanvas=host.OffscreenCanvas=Canvas;
          host.createCanvasElement=()=>new Canvas();
          host.Image=Image;host.ImageData=ImageData;host.Path2D=Path2D;
          host.requestAnimationFrame=fn=>setTimeout(()=>fn(Date.now()),16);
          host.cancelAnimationFrame=id=>clearTimeout(id);
          host.findElementById=host.getOffScreenCanvas=id=>linked.get(String(id))?.canvas||null;
          host.removeOffScreenCanvas=function(id){
            const item=linked.get(String(id));
            if(!item)return false;
            targets.delete(item.canvas._h);
            linked.delete(String(id));
            item.canvas.dispose();
            return true
          };
          // This function is held privately by the host. Only the owning
          // page's token may detach a view; unknown ids never create a surface.
          return function(id,token,attach,glOnly){
            const old=linked.get(id);
            if(!attach)return old?.token===token && host.removeOffScreenCanvas(id);
            if(old)return false;
            try{
              const item={token,canvas:new Canvas(300,150),pending:false};
              item.canvas._glOnly=glOnly;
              targets.set(item.canvas._h,item);linked.set(id,item);return true
            }catch(_){return false}
          }
        })(globalThis,globalThis.NativeGlobal,__ltMakeBitmap,atob,btoa,__nativeMeasureText,__ltFetchImage,__ltPresentBitmap,/*GL_FACTORY*/)
        """#
}
