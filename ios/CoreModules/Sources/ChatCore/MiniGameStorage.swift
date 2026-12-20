#if canImport(WebKit) && canImport(SwiftUI)
import Foundation

/// A foreground call updates the owning KV store before the game sees
/// success. A hide callback returns one bounded, ordered batch instead of
/// opening prompts while the system is suspending the render process.
enum MiniGameStorage {
    static let channel = "LiteTalk.MiniGame.Storage.v1"
    static let limit = 2 * 1_048_576

    /// One native hide invocation owns one batch. A timeout, cache clear or
    /// teardown that wins the lock prevents even a delayed task from writing.
    final class Hide: @unchecked Sendable {
        let stamp: UUID
        private let lock = NSLock()
        private var outcome: Bool?

        init(_ stamp: UUID) { self.stamp = stamp }

        func commit(_ wire: String, to storage: MiniProgramKVStore) {
            lock.withLock {
                guard outcome == nil else { return }
                outcome = MiniGameStorage.apply(wire, to: storage, duringHide: true)
            }
        }

        @discardableResult
        func finish() -> Bool {
            lock.withLock {
                if let outcome { return outcome }
                outcome = false
                return false
            }
        }
    }

    static func apply(_ wire: String, to store: MiniProgramKVStore, duringHide: Bool) -> Bool {
        guard wire.utf8.count <= limit,
              let rows = try? JSONSerialization.jsonObject(with: Data(wire.utf8)) as? [[String: String]],
              duringHide ? rows.count <= 256 : rows.count == 1 else { return false }
        guard !rows.isEmpty else { return true }
        var reset = false
        var edits = [String: (String, String)]()
        var removed = Set<String>()
        for row in rows {
            if row["method"] == "clearStorage", row.count == 1 {
                reset = true
                edits.removeAll()
                removed.removeAll()
                continue
            }
            guard let key = row["key"], !key.isEmpty, key.utf8.count <= 1024 else { return false }
            if row["method"] == "removeStorage", row.count == 2 {
                edits.removeValue(forKey: key)
                removed.insert(key)
                continue
            }
            guard row["method"] == "setStorage", row.count == 4, let data = row["data"],
                  data.utf8.count <= 1_048_576, let type = row["dataType"] else { return false }
            switch type {
            case "String": break
            case "Number": guard Double(data)?.isFinite == true else { return false }
            case "Boolean": guard data == "true" || data == "false" else { return false }
            case "Object":
                guard data == "null" || (try? JSONSerialization.jsonObject(with: Data(data.utf8))) != nil
                else { return false }
            default: return false
            }
            removed.remove(key)
            edits[key] = (data, type)
        }
        return store.setBatch(storageId: 0, values: edits.map { ($0.key, $0.value.0, $0.value.1) },
                              resetting: reset, deleting: removed, durable: duringHide)
    }

    static let source = #"""
        let hideWrites=null,hideBytes=0,pendingHide=null;
        const storagePrompt=host.prompt.bind(host);
        function change(name,key,value,o){
          let args={method:name};
          try{
            if(stopped||(hidden&&!hideWrites))throw new Error();
            if(name!=="clearStorage"){
              if(typeof key!=="string"||!key.length||sizeOf(key)>1024)throw new Error();
              args.key=key
            }
            if(name==="setStorage"){
              const data=typeof value==="string"?value:JSON.stringify(value);
              if(data==null||sizeOf(data)>1048576)throw new Error();
              const dataType=typeof value==="string"?"String":typeof value==="boolean"?"Boolean":
                typeof value==="number"&&Number.isFinite(value)?"Number":"Object";
              if(storageBytes()+sizeOf(data)-sizeOf(storage.get(key)?.data||"")+
                  (storage.has(key)?0:sizeOf(key))>10485760)throw new Error();
              args.data=data;args.dataType=dataType
            }
            const json=JSON.stringify(args);
            if(hideWrites){
              const total=hideBytes+sizeOf(json)+1;
              if(hideWrites.length>=256||total>2097152)throw new Error();
              hideBytes=total;hideWrites.push(json)
            }else if(storagePrompt("\#(channel)","["+json+"]")!=="ok")throw new Error();
            if(name==="setStorage")storage.set(key,{data:args.data,dataType:args.dataType});
            else if(name==="removeStorage")storage.delete(key);
            else storage.clear()
          }catch(_){
            if(o){queueMicrotask(()=>reject(name,o,"invalid data, inactive session or quota"));return}
            throw new Error(name+":fail local storage unavailable")
          }
          if(o){
            if(hideWrites)pendingHide.callbacks.push({name,o});
            else queueMicrotask(()=>success(name,o))
          }
        }
        function saveBeforeHide(){
          if(stopped||hidden||pendingHide)return null;
          pendingHide={before:new Map(storage),callbacks:[]};
          hideWrites=[];hideBytes=1;
          try{visibility(true);return "["+hideWrites.join(",")+"]"}
          finally{hideWrites=null}
        }
        Object.defineProperty(host,"__ltClearGameStorage",{value:()=>{
          storage.clear();
          pendingHide?.before.clear()
        }});
        Object.defineProperty(host,"__ltFinishGameSave",{value:accepted=>{
          const result=pendingHide;pendingHide=null;
          if(!result||stopped)return;
          if(!accepted){
            storage.clear();
            for(const [key,value] of result.before)storage.set(key,value)
          }
          for(const {name,o} of result.callbacks){
            try{accepted?success(name,o):reject(name,o,"save interrupted")}catch(e){report(e)}
          }
        }});
        """#
}
#endif
