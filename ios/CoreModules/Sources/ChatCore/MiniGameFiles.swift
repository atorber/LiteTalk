#if canImport(WebKit) && canImport(SwiftUI)
import Foundation

/// A synchronous result for JavaScript is not a synchronous disk read on the
/// main actor. Only a foreground game's main frame gets this local channel;
/// it cannot invoke service APIs, cross storage buckets, or choose an OS path.
enum MiniGameFiles {
    static let channel = "LiteTalk.MiniGame.File.v1"
    static let limit = 1_048_576
    static let methods: [String: [String]] = [
        "readFile": ["filePath"], "writeFile": ["filePath"], "appendFile": ["filePath"],
        "access": ["path"], "stat": ["path"], "unlink": ["filePath"],
        "mkdir": ["dirPath"], "readdir": ["dirPath"], "rmdir": ["dirPath"],
        "copyFile": ["srcPath", "destPath"], "rename": ["oldPath", "newPath"],
        "saveFile": ["tempFilePath", "filePath"], "getFileInfo": ["filePath"], "getSavedFileList": [],
        "getSavedFileInfo": ["filePath"], "removeSavedFile": ["filePath"], "truncate": ["filePath"],
        "open": ["filePath"], "close": [], "read": [], "write": [], "fstat": [], "ftruncate": [],
        "readCompressedFile": ["filePath"],
        "unzip": ["zipFilePath", "targetPath"], "readZipEntry": ["filePath"],
    ]

    static func perform(_ text: String, on fs: MiniProgramFileSystem) -> String? {
        guard text.utf8.count <= 2 * limit,
            let request = try? JSONSerialization.jsonObject(with: Data(text.utf8)) as? [String: Any],
            let method = request["method"] as? String,
            let params = request["params"] as? [String: Any], params["__nativeBuffers__"] == nil
        else { return nil }
        return reply(method, params, on: fs, synchronous: true)
    }

    static func reply(_ method: String, _ input: [String: Any], on fs: MiniProgramFileSystem, synchronous: Bool)
        -> String?
    {
        guard let keys = methods[method], input.count <= 10, input["storageId"] == nil else { return nil }
        if synchronous, ["unzip", "readZipEntry"].contains(method) { return nil }
        var params = input
        if method == "unzip", params["targetPath"] == nil, let dir = params["targetDirectory"] {
            params["targetPath"] = dir
            params.removeValue(forKey: "targetDirectory")
        }
        let maximum = synchronous ? limit : (["readFile", "readCompressedFile"].contains(method) ? 128 * limit : 64 * limit)
        let writeMax = synchronous ? limit : 64 * limit
        if method == "readCompressedFile", let algo = params["compressionAlgorithm"] as? String {
            guard ["br", "brotli"].contains(algo.lowercased()) else { return nil }
        }
        for name in ["position", "offset", "length", "bufferCapacity"] {
            if let value = params[name], !(value is NSNull) {
                guard let n = value as? NSNumber, CFGetTypeID(n) != CFBooleanGetTypeID(),
                    let count = value as? Int, count >= 0
                else { return nil }
            }
        }
        if ["read", "write", "close", "ftruncate", "fstat"].contains(method) {
            guard let fd = params["fd"] as? String, (1...18).contains(fd.utf8.count),
                fd.utf8.allSatisfy({ (48...57).contains($0) })
            else { return nil }
        }
        if method == "read" {
            guard let capacity = params["bufferCapacity"] as? Int, capacity <= maximum else { return nil }
        }
        if method == "truncate" || method == "ftruncate" {
            guard let size = (params["length"] ?? 0) as? Int, size <= 64 * limit else { return nil }
        }
        if let raw = params.removeValue(forKey: "__nativeBuffers__") {
            guard !synchronous, ["write", "appendFile", "writeFile"].contains(method), params["data"] == nil,
                let entries = raw as? [[String: Any]], entries.count == 1, entries[0]["key"] as? String == "data",
                let value = entries[0]["base64"] as? String
            else { return nil }
            params["data"] = value
            params["encoding"] = "base64"
        }
        for key in keys {
            if method == "saveFile", key == "filePath", params[key] == nil { continue }
            guard let path = params[key] as? String, !path.isEmpty, path.utf8.count <= 1024,
                path == path.trimmingCharacters(in: .whitespacesAndNewlines), !path.contains("\\"),
                !path.unicodeScalars.contains(where: { CharacterSet.controlCharacters.contains($0) }),
                path.rangeOfCharacter(from: CharacterSet(charactersIn: "%?#")) == nil,
                !path.split(separator: "/").contains(where: { $0 == ".." || $0 == "." }),
                let resolved = fs.resolve(path)
            else { return nil }
            let reading =
                ["access", "stat", "readFile", "readdir", "getFileInfo", "getSavedFileInfo", "readCompressedFile"].contains(method)
                || key == "srcPath" || key == "zipFilePath" || method == "readZipEntry"
                || (method == "open" && (params["flag"] as? String ?? "r") == "r")
            switch resolved {
            case .local(let url, let writable):
                guard path.hasPrefix("wxfile://"), reading || writable,
                    ["usr", "temp", "tmp_", "store_", "store/", "buffer/"].contains(where: { prefix in
                        let rest = path.dropFirst(9)
                        return prefix == "usr" || prefix == "temp"
                            ? rest == prefix || rest.hasPrefix(prefix + "/") : rest.hasPrefix(prefix)
                    })
                else { return nil }
                if !reading
                    && ["usr", "temp", "store"].contains(
                        String(path.dropFirst(9)).trimmingCharacters(in: CharacterSet(charactersIn: "/")))
                {
                    return nil
                }
                if ["copyFile", "saveFile", "getFileInfo"].contains(method), key != "destPath",
                    !(method == "saveFile" && key == "filePath")
                {
                    guard let values = try? url.resourceValues(forKeys: [.fileSizeKey, .isRegularFileKey]),
                        values.isRegularFile == true, let size = values.fileSize, size <= maximum
                    else { return nil }
                }
                if method == "saveFile" && key == "tempFilePath" {
                    guard path.hasPrefix("wxfile://tmp_") || path.hasPrefix("wxfile://temp/") else { return nil }
                }
                if method == "rename" && key == "oldPath" {
                    guard (try? url.resourceValues(forKeys: [.isRegularFileKey]))?.isRegularFile == true else {
                        return nil
                    }
                }
            case .package(let name):
                guard reading, !path.contains(":"),
                    !name.trimmingCharacters(in: CharacterSet(charactersIn: "/")).hasPrefix("__"),
                    !name.lowercased().hasSuffix(".js"),
                    ["readFile", "stat", "access", "getFileInfo", "readCompressedFile", "unzip", "readZipEntry"].contains(method)
                else { return nil }
                let relative = name.split(separator: "/").joined(separator: "/")
                guard !relative.isEmpty, !relative.hasPrefix("__") else { return nil }
                params[key] = "/" + relative
            }
        }
        if method == "stat" && params["recursive"] as? Bool == true { return nil }
        if ["writeFile", "appendFile", "write"].contains(method) {
            guard let value = params["data"] as? String else { return nil }
            if params["encoding"] as? String == "base64" {
                guard let data = Data(base64Encoded: value), data.count <= writeMax else { return nil }
            } else if value.utf8.count > writeMax {
                return nil
            }
        }
        let output = fs.perform(method, params, readLimit: maximum)
        guard output["errMsg"] as? String == method + ":ok",
            let body = try? JSONSerialization.data(withJSONObject: output), body.count <= 2 * maximum
        else { return nil }
        return String(decoding: body, as: UTF8.self)
    }

    static let source = #"""
        const fileReply=host.prompt.bind(host);
        function syncFile(method,params){
          const fail=()=>{throw new Error(method+"Sync:fail local file unavailable")};
          if(stopped||hidden)fail();
          if(params.data instanceof ArrayBuffer||ArrayBuffer.isView(params.data)){
            const raw=params.data;
            const bytes=raw instanceof ArrayBuffer?new Uint8Array(raw):new Uint8Array(raw.buffer,raw.byteOffset,raw.byteLength);
            if(bytes.length>1048576)fail();
            let text="";
            for(let at=0;at<bytes.length;at+=8192)text+=String.fromCharCode(...bytes.subarray(at,at+8192));
            params={...params,data:host.btoa(text),encoding:"base64"}
          }
          const args=JSON.stringify({method,params});
          if(args.length>2097152)fail();
          const text=fileReply("\#(channel)",args);
          if(!text)fail();
          const result=binary(JSON.parse(text));
          if(result?.errMsg!==method+":ok")fail();
          return result
        }
        fs.readFileSync=(filePath,encoding,position,length)=>syncFile("readFile",{filePath,encoding,position,length}).data;
        fs.readCompressedFileSync=(o={})=>syncFile("readCompressedFile",o).data;
        for(const op of ["writeFile","appendFile"])
          fs[op+"Sync"]=(filePath,data,encoding)=>{syncFile(op,{filePath,data,encoding})};
        fs.accessSync=path=>{syncFile("access",{path})};
        fs.unlinkSync=filePath=>{syncFile("unlink",{filePath})};
        fs.copyFileSync=(srcPath,destPath)=>{syncFile("copyFile",{srcPath,destPath})};
        fs.renameSync=(oldPath,newPath)=>{syncFile("rename",{oldPath,newPath})};
        fs.mkdirSync=(dirPath,recursive=false)=>{syncFile("mkdir",{dirPath,recursive})};
        fs.rmdirSync=(dirPath,recursive=false)=>{syncFile("rmdir",{dirPath,recursive})};
        fs.readdirSync=dirPath=>syncFile("readdir",{dirPath}).files;
        fs.saveFileSync=(tempFilePath,filePath)=>syncFile("saveFile",{tempFilePath,filePath}).savedFilePath;
        function gameStats(stat){
          stat.isDirectory=()=>(stat.mode&0xf000)===0x4000;
          stat.isFile=()=>(stat.mode&0xf000)===0x8000;
          return stat
        }
        fs.statSync=(path,recursive=false)=>gameStats(syncFile("stat",{path,recursive}).stats);
        fs.fstatSync=o=>gameStats(syncFile("fstat",o).stats);
        fs.openSync=o=>syncFile("open",o).fd;
        for(const name of ["close","truncate","ftruncate"])fs[name+"Sync"]=o=>{syncFile(name,o)};
        fs.writeSync=o=>({bytesWritten:syncFile("write",o).bytesWritten});
        function readPlan(o){
          const target=o.arrayBuffer;
          if(!(target instanceof ArrayBuffer))throw new Error();
          const params={fd:o.fd,length:o.length??0,position:o.position,offset:o.offset??0,bufferCapacity:target.byteLength};
          if(!Number.isSafeInteger(params.offset)||!Number.isSafeInteger(params.length)||
             params.offset<0||params.length<0||params.length>target.byteLength-params.offset)throw new Error();
          return {params,finish(result){
            if(!(result.arrayBuffer instanceof ArrayBuffer)||result.bytesRead!==result.arrayBuffer.byteLength||
                result.bytesRead>params.length)throw new Error();
            new Uint8Array(target).set(new Uint8Array(result.arrayBuffer),params.offset);
            return {arrayBuffer:target,bytesRead:result.bytesRead}
          }}
        }
        fs.readSync=o=>{
          try{const plan=readPlan(o);return plan.finish(syncFile("read",plan.params))}
          catch(_){throw new Error("readSync:fail invalid buffer or descriptor")}
        };
        for(const name of ["read","stat","fstat"])fs[name]=(o={})=>{
          let plan;
          try{if(name==="read")plan=readPlan(o)}catch(_){return failure(name,o,"invalid buffer")}
          const pending=request(name,{},plan?plan.params:o).then(r=>{
            try{
              if(plan)return {...plan.finish(r),errMsg:r.errMsg};
              r.stats=gameStats(r.stats);return r
            }catch(_){throw {errMsg:name+":fail invalid result"}}
          });
          if(hasCallbacks(o)){pending.then(r=>complete(o,true,r),e=>complete(o,false,e));return}
          pending.catch(()=>{});return pending
        };
        """#
}
#endif
