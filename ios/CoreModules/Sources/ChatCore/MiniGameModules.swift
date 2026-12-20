#if canImport(WebKit) && canImport(SwiftUI)
/// A package becomes available only after its verified entry has run. Concurrent
/// loads of an alias and its root share a single read and a single evaluation.
enum MiniGameModules {
    static let source = #"""
        const packages=new Map(),loading=new Map(),installed=new Map(),invalid=new Set();
        const pendingPackages=new Set();
        function cancelPackageLoads(){for(const abort of Array.from(pendingPackages))abort()}
        for(const item of resources)if(item.role==="package"){
          packages.set(item.name,item.root);
          packages.set(item.root.slice(0,-1),item.root)
        }
        function mountPackage(root,response){
          if(stopped||hidden||root!==response.root||response.role!=="package"||
              !["game.js","index.js"].includes(response.entry))unavailable(-2);
          const entry=root+response.entry,table=response.sources;
          const keys=Object.keys(table),created=[];
          if(!keys.includes(response.entry)||keys.length>128||!Number.isInteger(response.bytes))unavailable(-2);
          for(const key of keys){
            const path=root+key;
            if(canonical(path)!==path||!key.endsWith(".js")||typeof table[key]!=="string"||
                registry.has(path)||cache.has(path)||has(scripts,path))unavailable(-2)
          }
          const prefix=id=>{
            const key=canonical(id);
            return key.startsWith(root)?key:root+key
          };
          function register(id,factory){
            const key=prefix(id);
            define(key,factory);created.push(key)
          }
          const main={id:entry,exports:{},loaded:false};
          function local(id){
            const key=canonical(id,entry);
            if(!key.startsWith(root)){
              const relative=root+key;
              if([relative,relative+".js",relative+"/index.js"].some(p=>registry.has(p)||has(scripts,p)))
                return load(relative)
            }
            return load(id,entry)
          }
          try{
            const run=compile(table[response.entry]);
            for(const key of keys)if(key!==response.entry)scripts[root+key]=table[key];
            main.require=local;
            run.call(game,local,main,main.exports,register,plugin,entry,root.slice(0,-1));
            if(registry.has(entry))load(entry);
            else {main.loaded=true;cache.set(entry,main)}
          }catch(error){
            // Do not replay a possibly side-effecting entry on a second call.
            invalid.add(root);
            for(const key of keys)delete scripts[root+key];
            for(const key of created)registry.delete(key);
            for(const key of cache.keys())if(key.startsWith(root))cache.delete(key);
            throw error
          }
          installed.set(root,response.bytes);
          return response.bytes
        }
        function loadPackage(root){
          if(installed.has(root))return Promise.resolve(installed.get(root));
          if(loading.has(root))return loading.get(root);
          if(!root||invalid.has(root)||hidden||stopped)return Promise.reject(new Error());
          const promise=new Promise((resolve,reject)=>{
            let callback,timeout;
            function settle(){
              if(!pendingPackages.delete(abort))return false;
              clearTimeout(timeout);callbacks.delete(callback);
              return true
            }
            function abort(){if(settle())reject(new Error())}
            pendingPackages.add(abort);
            timeout=setTimeout(abort,30000);
            callback=invoke("ltGameLoadPackage",{root},r=>{
              if(!settle())return;
              if(r?.errMsg!=="ltGameLoadPackage:ok"){reject(new Error());return}
              try{resolve(mountPackage(root,r))}catch(e){reject(e)}
            })
          }).finally(()=>loading.delete(root));
          loading.set(root,promise);return promise
        }
        if(packages.size)wx.loadSubpackage=(o={})=>{
          const listeners=new Set();
          const name=typeof o.name==="string"?o.name.replace(/\/$/,""):"";
          const task={onProgressUpdate:fn=>add(listeners,fn),offProgressUpdate:fn=>remove(listeners,fn)};
          loadPackage(packages.get(name)).then(bytes=>{
            if(stopped)return;
            send(listeners,{progress:100,totalBytesWritten:bytes,totalBytesExpectedToWrite:bytes});
            success("loadSubpackage",o)
          },()=>{if(!stopped){pushDiag("subpkg","loadSubpackage failed");reject("loadSubpackage",o,"unavailable or invalid package")}});
          return task
        };
        if(packages.size)wx.loadSubPackage=wx.loadSubpackage;
        """#
}
#endif
