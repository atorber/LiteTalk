//! Embedded official WeChat Mini Program Base Library (`publicLib` v3.17.5).
//!
//! Stores gzip-compressed official base library scripts and caches decompressed
//! bytes lazily in process memory for cross-platform dual-thread hosts.

use std::io::Read;
use std::sync::OnceLock;

use flate2::read::GzDecoder;

pub const PUBLIC_LIB_VERSION: &str = "3.17.5";
pub const PUBLIC_LIB_UPDATE_TIME: &str = "2026.10.29 23:29:11";

const WA_SERVICE_MAIN_CONTEXT_GZ: &[u8] =
    include_bytes!("../assets/publiclib/WAServiceMainContext.js.gz");
const WA_SUB_CONTEXT_GZ: &[u8] = include_bytes!("../assets/publiclib/WASubContext.js.gz");
const WA_WEBVIEW_GZ: &[u8] = include_bytes!("../assets/publiclib/WAWebview.js.gz");
const WA_WORKER_GZ: &[u8] = include_bytes!("../assets/publiclib/WAWorker.js.gz");
const WA_WORKER_SUB_CONTEXT_GZ: &[u8] =
    include_bytes!("../assets/publiclib/WAWorkerSubContext.js.gz");
const WA_PAGE_FRAME_HTML: &[u8] = include_bytes!("../assets/publiclib/WAPageFrame.html");
const VERSION_JSON: &[u8] = include_bytes!("../assets/publiclib/version.json");

const OPTIONAL: &[(&str, &[u8])] = include!(concat!(env!("OUT_DIR"), "/optional_public_lib.rs"));

static WA_SERVICE_MAIN_CONTEXT: OnceLock<Vec<u8>> = OnceLock::new();
static WA_SUB_CONTEXT: OnceLock<Vec<u8>> = OnceLock::new();
static WA_WEBVIEW: OnceLock<Vec<u8>> = OnceLock::new();
static WA_WORKER: OnceLock<Vec<u8>> = OnceLock::new();
static WA_WORKER_SUB_CONTEXT: OnceLock<Vec<u8>> = OnceLock::new();

fn gunzip(gz: &[u8]) -> Vec<u8> {
    let mut decoder = GzDecoder::new(gz).take(32 * 1024 * 1024 + 1);
    let mut out = Vec::with_capacity(gz.len().saturating_mul(4));
    if decoder.read_to_end(&mut out).is_ok() && out.len() <= 32 * 1024 * 1024 {
        out
    } else {
        Vec::new()
    }
}

/// Read an official `publicLib` resource by file name or `/__publiclib__/<name>` path.
pub fn read_public_lib_file(path: &str) -> Option<(&'static str, Vec<u8>)> {
    let clean = path
        .split('?')
        .next()
        .unwrap_or(path)
        .trim()
        .trim_start_matches('/')
        .strip_prefix("__publiclib__/")
        .unwrap_or_else(|| {
            path.split('?')
                .next()
                .unwrap_or(path)
                .trim()
                .trim_start_matches('/')
        });

    match clean {
        "WAServiceMainContext.js" => Some((
            "application/javascript; charset=utf-8",
            WA_SERVICE_MAIN_CONTEXT
                .get_or_init(|| gunzip(WA_SERVICE_MAIN_CONTEXT_GZ))
                .clone(),
        )),
        "WASubContext.js" => Some((
            "application/javascript; charset=utf-8",
            WA_SUB_CONTEXT
                .get_or_init(|| gunzip(WA_SUB_CONTEXT_GZ))
                .clone(),
        )),
        "WAWebview.js" => Some((
            "application/javascript; charset=utf-8",
            WA_WEBVIEW.get_or_init(|| gunzip(WA_WEBVIEW_GZ)).clone(),
        )),
        "WAWorker.js" => Some((
            "application/javascript; charset=utf-8",
            WA_WORKER.get_or_init(|| gunzip(WA_WORKER_GZ)).clone(),
        )),
        "WAWorkerSubContext.js" => Some((
            "application/javascript; charset=utf-8",
            WA_WORKER_SUB_CONTEXT
                .get_or_init(|| gunzip(WA_WORKER_SUB_CONTEXT_GZ))
                .clone(),
        )),
        "WAPageFrame.html" => Some(("text/html; charset=utf-8", WA_PAGE_FRAME_HTML.to_vec())),
        "version.json" => Some(("application/json; charset=utf-8", VERSION_JSON.to_vec())),
        _ => {
            let (_, compressed) = OPTIONAL.iter().find(|(name, _)| *name == clean)?;
            let body = gunzip(compressed);
            if body.is_empty() || std::str::from_utf8(&body).is_err() {
                return None;
            }
            Some(("application/javascript; charset=utf-8", body))
        }
    }
}
