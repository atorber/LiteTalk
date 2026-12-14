//! Include only optional, version-matched SDK resources supplied at build
//! time. Never import library code from a running Mini Program's package.
use std::{env, fs, path::PathBuf};

fn main() {
    let root =
        PathBuf::from(env::var_os("CARGO_MANIFEST_DIR").unwrap()).join("assets/publiclib/3.17.5");
    println!("cargo:rerun-if-changed=assets/publiclib");
    // Existing pre-compressed SDKs use the versioned directory. A directory
    // of plain scripts additionally needs the companion release manifest.
    // Never search outside the build inputs or mix two copies of a library.
    if root.exists() {
        assert!(
            fs::symlink_metadata(&root).is_ok_and(|info| info.is_dir()),
            "invalid public library root"
        );
    }
    let manifest = root.join("version.json");
    let matched = manifest.exists();
    if matched {
        let info = fs::symlink_metadata(&manifest).expect("optional public library manifest");
        assert!(
            info.is_file() && info.len() <= 1024 * 1024,
            "invalid optional library manifest"
        );
        assert!(
            fs::read(&manifest)
                .expect("optional public library manifest")
                .as_slice()
                == include_bytes!("assets/publiclib/version.json"),
            "optional scripts must match the embedded public library release"
        );
    }
    let mut table = String::from("&[\n");
    for name in [
        "WACloud.js",
        "WAAppAd.js",
        "WARccEngineBaseFrontend.js",
        "WAAppRccEngine.js",
        "WAMidasSDK.js",
        "WAOrderMidasSDK.js",
        "WAIdaas.js",
        "WAProgneService.js",
        "WASplashAdFloatWindow.js",
        "WASubAppSclEngine.js",
    ] {
        let compressed = root.join(format!("{name}.gz"));
        let script = root.join(name);
        let (path, gzip) = match (compressed.exists(), script.exists()) {
            (true, false) => (compressed, true),
            (false, true) if matched => (script, false),
            (false, false) => continue,
            (false, true) => panic!("missing companion release manifest for {name}"),
            (true, true) => panic!("ambiguous optional library {name}"),
        };
        let info = fs::symlink_metadata(&path).expect("optional library metadata");
        assert!(
            info.is_file()
                && info.len() > 0
                && info.len() <= (if gzip { 16 } else { 32 }) * 1024 * 1024,
            "invalid optional library {name}"
        );
        table.push_str(&format!(
            "({name:?}, include_bytes!({path:?}) as &[u8],{gzip}),\n"
        ));
    }
    table.push_str("]\n");
    let output = PathBuf::from(env::var_os("OUT_DIR").unwrap()).join("optional_public_lib.rs");
    fs::write(output, table).expect("write optional SDK table");
}
