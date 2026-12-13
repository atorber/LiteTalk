//! Include only optional, version-matched SDK resources supplied at build
//! time. Never import library code from a running Mini Program's package.
use std::{env, fs, path::PathBuf};

fn main() {
    let root =
        PathBuf::from(env::var_os("CARGO_MANIFEST_DIR").unwrap()).join("assets/publiclib/3.17.5");
    println!("cargo:rerun-if-changed=assets/publiclib");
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
        let path = root.join(format!("{name}.gz"));
        if !path.exists() {
            continue;
        }
        let info = fs::symlink_metadata(&path).expect("optional library metadata");
        assert!(
            info.is_file() && info.len() > 0 && info.len() <= 16 * 1024 * 1024,
            "invalid optional library {name}"
        );
        table.push_str(&format!("({name:?}, include_bytes!({path:?}) as &[u8]),\n"));
    }
    table.push_str("]\n");
    let output = PathBuf::from(env::var_os("OUT_DIR").unwrap()).join("optional_public_lib.rs");
    fs::write(output, table).expect("write optional SDK table");
}
