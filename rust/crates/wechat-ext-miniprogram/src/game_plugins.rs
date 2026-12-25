//! Mini Game plugin declarations and package resolution.
//! An alias in app-config.json is a dependency, not a grant to fetch another
//! application. Only the authenticated version metadata can authorize a remote
//! plugin. Embedded code stays scoped to its own unprivileged game realm.
use crate::{
    fetch_plugin_package_cached, rpc_wxa_attr_sync, MiniProgramDiskCache, MiniProgramLaunchContext,
    MiniProgramMetadata, MiniProgramPackage, WxaPluginInfo,
};
use serde_json::{json, Value};
use std::collections::BTreeMap;
use std::time::Duration;
use wechat_ext_rpc::ExtensionRpcSession;

#[path = "game_delivery.rs"]
mod delivery;

const MAX_PLUGINS: usize = 8;
const MAX_FILES: usize = 128;
const MAX_BYTES: usize = 8 * 1024 * 1024;

#[derive(Debug, Clone, PartialEq, Eq)]
struct Declaration {
    name: String,
    provider: String,
    version: String,
    isolated: bool,
}

fn provider_id(value: &str) -> bool {
    value.len() == 18
        && value.starts_with("wx")
        && value.as_bytes()[2..]
            .iter()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(b))
}

fn alias(value: &str) -> bool {
    (1..=64).contains(&value.len())
        && !matches!(value, "__proto__" | "prototype" | "constructor")
        && value
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
}

fn version(v: &Value) -> Option<String> {
    if let Some(n) = v.as_u64() {
        return (n > 0 && n <= u32::MAX as u64).then(|| n.to_string());
    }
    let text = v.as_str()?;
    if text == "latest" {
        return Some(text.into());
    }
    if text.len() > 32 {
        return None;
    }
    let mut parts = text.split('.');
    let components = parts.clone().count();
    if !matches!(components, 1 | 3)
        || !parts.all(|p| p.parse::<u32>().is_ok_and(|n| n.to_string() == p))
        || text == "0"
    {
        return None;
    }
    Some(text.into())
}

fn declarations(pkg: &MiniProgramPackage) -> (Vec<Declaration>, usize) {
    let game = pkg
        .get_file("/game.json")
        .filter(|f| f.len() <= 256 * 1024)
        .and_then(|bytes| serde_json::from_slice::<Value>(bytes).ok());
    let raw_game = pkg
        .config
        .extra
        .get("gamePlugins")
        .or_else(|| game.as_ref().and_then(|g| g.get("gamePlugins")));
    if let Some(val) = raw_game {
        if !val.is_object() {
            return (vec![], 1);
        }
    }
    let raw_plugins = if pkg.config.plugins.is_object() {
        Some(&pkg.config.plugins)
    } else {
        game.as_ref()
            .and_then(|g| g.get("plugins"))
            .filter(|v| v.is_object())
    };
    let mut entries = serde_json::Map::new();
    if let Some(obj) = raw_game.and_then(|v| v.as_object()) {
        for (k, v) in obj {
            entries.insert(k.clone(), v.clone());
        }
    }
    if let Some(obj) = raw_plugins.and_then(|v| v.as_object()) {
        for (k, v) in obj {
            entries.entry(k.clone()).or_insert_with(|| v.clone());
        }
    }
    if entries.is_empty() {
        return (vec![], 0);
    }
    if entries.len() > MAX_PLUGINS {
        return (vec![], entries.len());
    }
    let mut requested = Vec::new();
    for (name, v) in &entries {
        let Some(provider) = v["provider"]
            .as_str()
            .filter(|p| provider_id(p) && *p != pkg.app_id)
        else {
            continue;
        };
        if !alias(name) {
            continue;
        }
        let isolated = if let Some(contexts) = v.get("contexts") {
            let Some(list) = contexts.as_array() else {
                continue;
            };
            if list.len() != 1 || list[0]["type"] != "isolatedContext" {
                continue;
            }
            true
        } else {
            false
        };
        let Some(version) = version(&v["version"]) else {
            continue;
        };
        requested.push(Declaration {
            name: name.clone(),
            provider: provider.into(),
            version,
            isolated,
        });
    }
    let mut counts = BTreeMap::new();
    for dep in &requested {
        *counts.entry(dep.provider.clone()).or_insert(0) += 1;
    }
    // A provider must have exactly one pin and one isolated realm.
    requested.retain(|d| counts[&d.provider] == 1);
    let skipped = entries.len() - requested.len();
    (requested, skipped)
}

fn valid_digest(hash: &str) -> bool {
    hash.len() == 32 && hash.bytes().all(|c| c.is_ascii_hexdigit())
}

fn integrated_widgets(m: &MiniProgramMetadata) -> impl Iterator<Item = &crate::WxaWidgetInfo> {
    m.widgets
        .iter()
        .chain(
            m.modules
                .iter()
                .filter(|module| matches!(module.name.as_str(), "" | "__APP__"))
                .flat_map(|module| &module.widgets),
        )
        .filter(|row| row.package_type == 22)
}

fn game_service(m: &MiniProgramMetadata) -> bool {
    matches!(m.app_service_type, None | Some(4 | 19))
}

/// A game may also advertise a legacy full package. Only the matching game
/// widget's digest binds its separated plugins; never select by array position.
pub(crate) fn widget_hash(m: &MiniProgramMetadata) -> Option<&str> {
    if !game_service(m) {
        return None;
    }
    let mut hashes = integrated_widgets(m)
        .map(|w| w.md5.as_str())
        .filter(|s| !s.is_empty());
    let first = hashes.next()?;
    (valid_digest(first) && hashes.all(|h| first.eq_ignore_ascii_case(h))).then_some(first)
}

fn host_verified(meta: &MiniProgramMetadata, raw: &[u8]) -> bool {
    if !game_service(meta) {
        return false;
    }
    if integrated_widgets(meta).any(|widget| !widget.md5.is_empty()) {
        return widget_hash(meta)
            .is_some_and(|hash| crate::crypto::package_digest_matches(raw, Some(hash)));
    }
    crate::lookup_main_md5(meta)
        .filter(|h| valid_digest(h))
        .is_some_and(|hash| crate::crypto::package_digest_matches(raw, Some(&hash)))
}

fn assignments(m: &MiniProgramMetadata) -> impl Iterator<Item = &WxaPluginInfo> {
    m.game_widget_plugins
        .iter()
        .flatten()
        .chain(m.game_plugin_grants.iter().flatten())
        .chain(&m.plugins)
}

fn grant<'a>(m: &'a MiniProgramMetadata, d: &Declaration) -> Option<&'a WxaPluginInfo> {
    if !game_service(m) {
        return None;
    }
    let mut all = assignments(m).filter(|p| p.provider == d.provider);
    let item = all.next()?;
    let widget = m
        .game_widget_plugins
        .as_ref()
        .is_some_and(|rows| rows.iter().any(|p| p.provider == d.provider));
    if m.game_widget_plugins.is_some() && integrated_widgets(m).next().is_some() && !widget {
        return None;
    }
    let dynamic = widget && d.version == "latest" && item.resolve_latest && item.md5.is_empty();
    if (!dynamic && (item.inner_version == 0 || !valid_digest(&item.md5)))
        || delivery::prefix(item).is_none()
        || all.any(|other| {
            other.inner_version != item.inner_version
                || !other.md5.eq_ignore_ascii_case(&item.md5)
                || other.resolve_latest != item.resolve_latest
                || (!other.prefix_path.is_empty() && other.prefix_path != item.prefix_path)
                || (!other.version_desc.is_empty() && other.version_desc != item.version_desc)
        })
    {
        return None;
    }
    if let Ok(pin) = d.version.parse::<u32>() {
        if item.inner_version != pin {
            return None;
        }
    } else if d.version != "latest"
        && !item.version_desc.is_empty()
        && d.version != item.version_desc
    {
        return None;
    }
    Some(item)
}

fn roots(provider: &str) -> [String; 2] {
    [
        format!("/__plugins__/{provider}/"),
        format!("/__plugin__/{provider}/"),
    ]
}

fn has_root(pkg: &MiniProgramPackage, base: &str) -> bool {
    pkg.files
        .range(base.to_owned()..)
        .next()
        .is_some_and(|(k, _)| k.starts_with(base))
}

fn local_script(p: &str) -> bool {
    p.ends_with(".js") && local_asset(p)
}

fn local_asset(p: &str) -> bool {
    (1..=512).contains(&p.len())
        && !p.starts_with("__")
        && !p.contains(['\\', ':', '%', '?', '#'])
        && !p.chars().any(char::is_control)
        && p.split('/').all(|part| !matches!(part, "" | "." | ".."))
}

pub(crate) fn sha256(bytes: &[u8]) -> String {
    hex::encode(ring::digest::digest(&ring::digest::SHA256, bytes).as_ref())
}

// Some compiled packages declare a logical main in plugin.json, but ship
// one physical plugin.js containing provider-scoped define() registrations.
// This is a format preflight, not an authority or a JS parser. The isolated
// worker must actually register the same module before its exports are used.
fn compiled_main(bytes: &[u8], provider: &str, main: &str) -> bool {
    let Ok(source) = std::str::from_utf8(bytes) else {
        return false;
    };
    let source = source.trim_start_matches('\u{feff}').trim_start();
    if !source.starts_with("define(") {
        return false;
    }
    let names = roots(provider).map(|root| format!("{}{main}", &root[1..]));
    source
        .split("define(")
        .skip(1)
        .filter(|part| {
            let arg = part.trim_start();
            let Some(quote @ ('\'' | '"')) = arg.chars().next() else {
                return false;
            };
            arg[1..].split_once(quote).is_some_and(|(key, rest)| {
                key.len() <= 512
                    && names.iter().any(|name| name == key)
                    && rest.trim_start().starts_with(',')
            })
        })
        .take(2)
        .count()
        == 1
}

fn describe(pkg: &MiniProgramPackage, d: &Declaration, m: Option<&MiniProgramMetadata>) -> Value {
    let context = if d.isolated { "isolatedContext" } else { "gameContext" };
    let mut out = json!({"alias":d.name,"provider":d.provider,"version":d.version,"context":context,"state":"invalid"});
    let approved = m
        .filter(|v| v.app_id == pkg.app_id)
        .and_then(|v| grant(v, d));
    let outcome = m
        .filter(|meta| meta.app_id == pkg.app_id)
        .and_then(|meta| meta.game_plugin_status.get(&d.provider))
        .copied();
    let found: Vec<_> = roots(&d.provider)
        .into_iter()
        .filter(|root| has_root(pkg, root))
        .collect();
    if found.is_empty() {
        out["state"] = json!(if let Some(code) = outcome {
            code
        } else if approved.is_some() {
            "missing"
        } else if m
            .filter(|v| v.app_id == pkg.app_id)
            .is_some_and(|v| assignments(v).any(|pin| pin.provider == d.provider))
        {
            "invalidAssignment"
        } else {
            "unresolved"
        });
        return out;
    }
    let [root] = found.as_slice() else { return out };
    if let Some(source @ ("cache" | "download")) = outcome {
        out["delivery"] = json!(source);
    }
    let mount = approved
        .and_then(delivery::prefix)
        .filter(|p| !p.is_empty() && !p.starts_with("__"));
    if let Some(name) = mount {
        out["mount"] = json!(name);
    }
    let mut main = None;
    let mut declared_version = None;
    for name in ["plugin.json", "plugin-config.json"] {
        if let Some(bytes) = pkg.files.get(&format!("{root}{name}")) {
            if bytes.len() > 256 * 1024 {
                return out;
            }
            let Ok(meta) = serde_json::from_slice::<Value>(bytes) else {
                return out;
            };
            if !meta.is_object()
                || ["provider", "appId", "appid"]
                    .iter()
                    .any(|key| meta.get(key).is_some_and(|value| value != &d.provider))
            {
                return out;
            }
            if let Some(raw) = meta.get("version") {
                let Some(pin) = version(raw) else { return out };
                if declared_version
                    .replace(pin.clone())
                    .is_some_and(|prev| prev != pin)
                {
                    return out;
                }
            }
            if let Some(raw) = meta.get("main") {
                let Some(path) = raw.as_str() else { return out };
                let path = path.strip_prefix("./").unwrap_or(path);
                let scoped = path.strip_prefix('/').unwrap_or(path);
                let path = roots(&d.provider)
                    .iter()
                    .find_map(|base| scoped.strip_prefix(&base[1..]))
                    .or_else(|| mount.and_then(|p| scoped.strip_prefix(p)?.strip_prefix('/')))
                    .unwrap_or(path);
                let path = if path.ends_with(".js") {
                    path.to_owned()
                } else {
                    format!("{path}.js")
                };
                if !local_script(&path)
                    || main.replace(path.clone()).is_some_and(|prev| prev != path)
                {
                    return out;
                }
            }
        }
    }
    let version_ok = if d.version == "latest" || approved.is_some() {
        true
    } else {
        declared_version.as_ref() == Some(&d.version)
    };
    if !version_ok {
        out["state"] = json!("versionMismatch");
        return out;
    }
    let Some(main) = main.or_else(|| {
        [
            "plugin.js",
            "index.js",
            "game.js",
            "app-service.js",
            "appservice.js",
        ]
        .into_iter()
        .find(|p| pkg.files.contains_key(&format!("{root}{p}")))
        .map(str::to_owned)
    }) else {
        return out;
    };
    let mut size = 0usize;
    let mut files = Vec::new();
    for (name, bytes) in pkg.files.range(root.clone()..) {
        let Some(path) = name.strip_prefix(root) else {
            break;
        };
        let data = path.ends_with(".json")
            && !matches!(
                path,
                "app-config.json" | "plugin.json" | "plugin-config.json" | "game.json"
            );
        if !path.ends_with(".js") && !data {
            continue;
        }
        size = size.saturating_add(bytes.len());
        if bytes.is_empty()
            || size > MAX_BYTES
            || files.len() >= MAX_FILES
            || !local_asset(path)
            || (data && bytes.len() > 512 * 1024)
        {
            return out;
        }
        files.push(json!({"path":path,"bytes":bytes.len(),"sha256":sha256(bytes)}));
    }
    if files.iter().any(|file| file["path"] == main) {
        out["entry"] = json!(main);
    } else {
        let Some(bundle) = pkg.files.get(&format!("{root}plugin.js")) else {
            return out;
        };
        if files
            .iter()
            .filter(|file| file["path"].as_str().is_some_and(local_script))
            .count()
            != 1
            || !compiled_main(bundle, &d.provider, &main)
        {
            return out;
        }
        out["entry"] = json!("plugin.js");
        out["moduleEntry"] = json!(main);
    }
    out["root"] = json!(root);
    out["files"] = Value::Array(files);
    out["state"] = json!("available");
    out
}

pub(crate) fn plan(pkg: &MiniProgramPackage, meta: Option<&MiniProgramMetadata>) -> Value {
    let (declarations, invalid) = declarations(pkg);
    let mut total = 0usize;
    let plugins:Vec<_>=declarations.iter().map(|d|{
        let mut descriptor=describe(pkg,d,meta);
        if let Some(files)=descriptor["files"].as_array() {
            let size:usize=files.iter().map(|f|f["bytes"].as_u64().unwrap_or(0) as usize).sum();
            if total+size>16*1024*1024 {
                let context = if d.isolated { "isolatedContext" } else { "gameContext" };
                descriptor=json!({"alias":d.name,"provider":d.provider,"version":d.version,"context":context,"state":"limit"});
            }else{total+=size}
        }
        descriptor
    }).collect();
    json!({"plugins":plugins,"skipped":invalid})
}

// Refresh only plugin assignments from a matching host revision. A signed
// deployment with no assignments is a valid answer, not permission to scan
// providers, use an unrelated cached version or manufacture a plugin.
fn merge_refresh(current: &mut MiniProgramMetadata, fresh: MiniProgramMetadata) -> bool {
    let same_hash = |a: &str, b: &str| valid_digest(a) && a.eq_ignore_ascii_case(b);
    let compatible = match (widget_hash(current), widget_hash(&fresh)) {
        (Some(a), Some(b)) => {
            same_hash(a, b)
                && (current.version_md5.is_empty()
                    || fresh.version_md5.is_empty()
                    || same_hash(&current.version_md5, &fresh.version_md5))
        }
        _ => same_hash(&current.version_md5, &fresh.version_md5),
    };
    if current.app_id != fresh.app_id
        || current.app_version == 0
        || current.app_version != fresh.app_version
        || !compatible
        || !game_service(current)
        || !game_service(&fresh)
        || fresh.game_plugin_grants.is_none()
        || fresh.game_widget_plugins.is_none()
    {
        return false;
    }
    current.plugins = fresh.plugins;
    current.game_plugin_grants = fresh.game_plugin_grants;
    current.game_widget_plugins = fresh.game_widget_plugins;
    current.app_service_type = fresh.app_service_type.or(current.app_service_type);
    true
}

fn is_external(pkg: &MiniProgramPackage, dep: &Declaration) -> bool {
    roots(&dep.provider).iter().all(|root| !has_root(pkg, root))
}

// Load all pinned cache hits before starting any optional network transfer.
// One slow provider must never starve a verified cached sibling.
fn mount_cached<'a>(
    deps: &[Declaration],
    meta: &'a MiniProgramMetadata,
    pkg: &mut MiniProgramPackage,
    cache: Option<&MiniProgramDiskCache>,
) -> Vec<&'a WxaPluginInfo> {
    if pkg.app_id != meta.app_id {
        return Vec::new();
    }
    let mut missing = Vec::new();
    for d in deps {
        if !is_external(pkg, d) {
            continue;
        }
        let Some(pin) = grant(meta, d) else { continue };
        if !delivery::mount_disk(pkg, d, pin, cache) {
            missing.push(pin);
        }
    }
    missing
}

fn extended_lib_enabled(val: &serde_json::Value) -> bool {
    match val {
        serde_json::Value::Bool(b) => *b,
        serde_json::Value::String(s) => !s.trim().is_empty() && s != "false",
        serde_json::Value::Object(_) => true,
        _ => false,
    }
}

fn contains_ascii(haystack: &[u8], needle: &[u8]) -> bool {
    !needle.is_empty() && haystack.windows(needle.len()).any(|w| w == needle)
}

fn declared_extended_libs(pkg: &MiniProgramPackage) -> Vec<&'static str> {
    let mut libs = Vec::new();
    let mut inspect_obj = |obj: Option<&serde_json::Value>| {
        let Some(ext) = obj.and_then(|v| v.as_object()) else {
            return;
        };
        if ext.get("weui").is_some_and(extended_lib_enabled) && !libs.contains(&"wxfa43a4a7041a84de")
        {
            libs.push("wxfa43a4a7041a84de");
        }
        if ext.get("kbone").is_some_and(extended_lib_enabled)
            && !libs.contains(&"wx0354ba48aadc0ab2")
        {
            libs.push("wx0354ba48aadc0ab2");
        }
    };
    inspect_obj(pkg.config.extra.get("useExtendedLib"));
    for sp in &pkg.config.sub_packages {
        inspect_obj(sp.extra.get("useExtendedLib"));
    }

    if !libs.contains(&"wxfa43a4a7041a84de")
        && pkg.get_file("/miniprogram_npm/weui-miniprogram/icon/icon.js").is_none()
        && pkg
            .get_file("/miniprogram_npm/weui-miniprogram/half-screen-dialog/half-screen-dialog.js")
            .is_none()
    {
        const WEUI_NEEDLE: &[u8] = b"miniprogram_npm/weui-miniprogram/";
        let mut found = [
            "/app-config.json",
            "/app-service.js",
            "/appservice.app.js",
            "/common.app.js",
        ]
        .iter()
        .any(|path| pkg.get_file(path).is_some_and(|b| contains_ascii(b, WEUI_NEEDLE)));
        if !found {
            for sp in &pkg.config.sub_packages {
                let root = sp.root.trim().trim_matches('/');
                if root.is_empty() {
                    continue;
                }
                if ["app-service.js", "appservice.app.js", "common.app.js"]
                    .iter()
                    .any(|name| {
                        let p = format!("/{root}/{name}");
                        pkg.get_file(&p).is_some_and(|b| contains_ascii(b, WEUI_NEEDLE))
                    })
                {
                    found = true;
                    break;
                }
            }
        }
        if found {
            libs.push("wxfa43a4a7041a84de");
        }
    }

    if !libs.contains(&"wx0354ba48aadc0ab2") {
        if pkg.get_file("/app-config.json").is_some_and(|b| {
            contains_ascii(b, b"miniprogram_npm/kbone") || contains_ascii(b, b"kbone-ui")
        }) {
            libs.push("wx0354ba48aadc0ab2");
        }
    }
    libs
}

fn has_mounted_plugin_or_weui(pkg: &MiniProgramPackage, provider: &str) -> bool {
    let p1 = format!("/__plugins__/{provider}/");
    let p2 = format!("/__extended__/{provider}/");
    if pkg
        .files
        .keys()
        .any(|k| k.starts_with(&p1) || k.starts_with(&p2))
    {
        return true;
    }
    provider == "wxfa43a4a7041a84de"
        && (pkg.get_file("/miniprogram_npm/weui-miniprogram/icon/icon.js").is_some()
            || pkg
                .get_file("/miniprogram_npm/weui-miniprogram/half-screen-dialog/half-screen-dialog.js")
                .is_some())
}

pub(crate) async fn mount(
    rpc: &ExtensionRpcSession,
    launch: &MiniProgramLaunchContext,
    meta: &mut MiniProgramMetadata,
    pkg: &mut MiniProgramPackage,
    cache: Option<&MiniProgramDiskCache>,
    running: u32,
    host_bytes: &[u8],
    progress: Option<&crate::LaunchProgressTracker>,
) {
    if !crate::runtime::is_mini_game(pkg) {
        // Ordinary page plugins keep their existing service/view lifecycle.
        let needed_ext = declared_extended_libs(pkg);
        let missing_ext_pin = needed_ext.iter().any(|provider| {
            !has_mounted_plugin_or_weui(pkg, provider)
                && !meta
                    .plugins
                    .iter()
                    .any(|p| p.provider == *provider && p.inner_version > 0)
        });
        if missing_ext_pin
            && !launch.is_built_in_demo
            && launch.local_wxapkg_base64.is_none()
            && launch.version_type == 0
            && !launch.app_id.is_empty()
        {
            match tokio::time::timeout(
                Duration::from_millis(4000),
                rpc_wxa_attr_sync(
                    rpc,
                    launch.username.as_deref(),
                    Some(&launch.app_id),
                    launch.scene,
                ),
            )
            .await
            {
                Ok(Ok(fresh)) if !fresh.plugins.is_empty() => {
                    let fresh_count = fresh.plugins.len();
                    for pl in fresh.plugins {
                        if let Some(existing) =
                            meta.plugins.iter_mut().find(|p| p.provider == pl.provider)
                        {
                            if existing.inner_version == 0 && pl.inner_version > 0 {
                                existing.inner_version = pl.inner_version;
                            }
                            if existing.md5.is_empty() && !pl.md5.is_empty() {
                                existing.md5 = pl.md5;
                            }
                            if existing.prefix_path.is_empty() && !pl.prefix_path.is_empty() {
                                existing.prefix_path = pl.prefix_path;
                            }
                        } else {
                            meta.plugins.push(pl);
                        }
                    }
                    meta.has_separated_plugins |= fresh.has_separated_plugins;
                    if let Some(c) = cache {
                        let _ = c.save_attr(meta);
                    }
                    if let Some(p) = progress {
                        p.log("plugins", format!("attr_refresh plugins={fresh_count}"));
                    }
                }
                Ok(Ok(_)) => {
                    if let Some(p) = progress {
                        p.log("plugins", "attr_refresh plugins=0");
                    }
                }
                Ok(Err(e)) => {
                    if let Some(p) = progress {
                        p.log("plugins", format!("attr_refresh err={e:#}"));
                    }
                }
                Err(_) => {
                    if let Some(p) = progress {
                        p.log("plugins", "attr_refresh timeout");
                    }
                }
            }
        }
        for item in &meta.plugins {
            match fetch_plugin_package_cached(rpc, launch, item, cache).await {
                Ok(other) => {
                    let count = other.files.len();
                    pkg.merge_plugin(&item.provider, other);
                    if let Some(p) = progress {
                        p.log(
                            "plugins",
                            format!("mounted {} v{} files={count}", item.provider, item.inner_version),
                        );
                    }
                }
                Err(e) => {
                    if let Some(p) = progress {
                        p.log(
                            "plugins",
                            format!("mount failed {} v{}: {e:#}", item.provider, item.inner_version),
                        );
                    }
                }
            }
        }
        for provider in needed_ext {
            if has_mounted_plugin_or_weui(pkg, provider) {
                continue;
            }
            let synth = WxaPluginInfo {
                provider: provider.to_string(),
                ..Default::default()
            };
            match fetch_plugin_package_cached(rpc, launch, &synth, cache).await {
                Ok(other) => {
                    let count = other.files.len();
                    pkg.merge_plugin(provider, other);
                    if let Some(p) = progress {
                        p.log("plugins", format!("mounted extendedLib {provider} files={count}"));
                    }
                }
                Err(e) => {
                    if let Some(p) = progress {
                        p.log("plugins", format!("extendedLib {provider} failed: {e:#}"));
                    }
                }
            }
        }
        return;
    }
    let (deps, skipped) = declarations(pkg);
    let total_decls = deps.len();
    if deps.is_empty()
        || launch.is_built_in_demo
        || launch.local_wxapkg_base64.is_some()
        || launch.version_type != 0
        || launch.account_username.as_deref().is_none_or(str::is_empty)
        || !provider_id(&launch.app_id)
        || meta.app_id != launch.app_id
        || meta.app_id != pkg.app_id
        || running == 0
        || running != meta.app_version
    {
        return;
    }
    let external: Vec<_> = deps.iter().filter(|d| is_external(pkg, d)).cloned().collect();
    if let Some(p) = progress {
        let decl_summary: Vec<String> = deps
            .iter()
            .map(|d| format!("{}:{}", d.name, if d.isolated { "isolated" } else { "game" }))
            .collect();
        p.log(
            "plugins",
            format!(
                "decls={total_decls} [{}] skipped={skipped} external={} app_service_type={:?} widgets={} widget_plugins={} grants={} page_plugins={}",
                decl_summary.join(","),
                external.len(),
                meta.app_service_type,
                meta.widgets.len(),
                meta.game_widget_plugins.as_ref().map_or(0, Vec::len),
                meta.game_plugin_grants.as_ref().map_or(0, Vec::len),
                meta.plugins.len()
            ),
        );
    }
    if external.is_empty() {
        return;
    }
    meta.game_plugin_status.clear();
    let deadline = tokio::time::Instant::now() + Duration::from_secs(18);
    let legacy = meta.game_widget_plugins.is_none() || meta.game_plugin_grants.is_none();
    let mut refresh_error = None;
    if legacy
        && game_service(meta)
        && (valid_digest(&meta.version_md5) || widget_hash(meta).is_some())
        && external
            .iter()
            .any(|d| grant(meta, d).is_none() || integrated_widgets(meta).next().is_some())
    {
        // A previous parser persisted empty gamePluginGrants even when the
        // release did contain a widget list. Refresh the host only, once.
        match tokio::time::timeout(
            Duration::from_millis(4000),
            rpc_wxa_attr_sync(
                rpc,
                launch.username.as_deref(),
                Some(&launch.app_id),
                launch.scene,
            ),
        )
        .await
        {
            Ok(Ok(fresh)) if host_verified(&fresh, host_bytes) => {
                if merge_refresh(meta, fresh) {
                    if let Some(cache) = cache {
                        let _ = cache.save_attr(meta);
                    }
                    if let Some(p) = progress {
                        p.log("plugins", "attr_refresh=ok");
                    }
                } else {
                    refresh_error = Some("hostMismatch");
                }
            }
            Ok(Ok(_)) => refresh_error = Some("hostMismatch"),
            Ok(Err(_)) => refresh_error = Some("catalogUnavailable"),
            Err(_) => refresh_error = Some("catalogTimeout"),
        }
        if let (Some(p), Some(err)) = (progress, refresh_error) {
            p.log("plugins", format!("attr_refresh={err}"));
        }
    }
    if !host_verified(meta, host_bytes) {
        if let Some(p) = progress {
            p.log("plugins", "host_verified=false");
        }
        for d in &external {
            meta.game_plugin_status
                .insert(d.provider.clone(), "hostMismatch");
        }
        return;
    }
    if let Some(code) = refresh_error {
        for d in &external {
            meta.game_plugin_status.insert(d.provider.clone(), code);
        }
        return;
    }
    let missing: Vec<_> = mount_cached(&external, meta, pkg, cache)
        .into_iter()
        .cloned()
        .collect();
    for d in &external {
        if !is_external(pkg, d) {
            meta.game_plugin_status.insert(d.provider.clone(), "cache");
        }
    }
    let jobs = missing
        .into_iter()
        .filter_map(|pin| {
            let d = external.iter().find(|d| d.provider == pin.provider)?;
            Some((d.clone(), pin))
        })
        .collect();
    delivery::download(
        rpc,
        launch.scene,
        jobs,
        deadline,
        pkg,
        cache,
        &mut meta.game_plugin_status,
    )
    .await;
    if let Some(p) = progress {
        if let Some(rows) = plan(pkg, Some(meta))["plugins"].as_array() {
            for row in rows {
                let alias = row["alias"].as_str().unwrap_or("-");
                let provider = row["provider"].as_str().unwrap_or("-");
                let state = row["state"].as_str().unwrap_or("-");
                let delivery = row["delivery"].as_str().unwrap_or("-");
                p.log(
                    "plugins",
                    format!("alias={alias} provider={provider} state={state} delivery={delivery}"),
                );
            }
        }
    }
}

/// Do not allow a fallback delivery URL to replace the version or digest the
/// authenticated host pinned. Some legacy replies omit their package echo.
pub(crate) fn matching_download(
    plugin: &WxaPluginInfo,
    item: &crate::protocol::DownloadUrlItem,
) -> bool {
    check_download(plugin, item).is_ok()
}

// Keep the ordinary-plugin predicate and the game diagnostic on the same
// checks. Return only stable categories, never the URL, provider or hash.
fn check_download(
    plugin: &WxaPluginInfo,
    item: &crate::protocol::DownloadUrlItem,
) -> Result<(), &'static str> {
    if item.errcode != 0 {
        return Err("denied");
    }
    if item.url.is_empty() {
        return Err("noDelivery");
    }
    if item.is_patch || item.is_zstd {
        return Err("deliveryEncoding");
    }
    let is_ext = crate::runtime::is_extended_lib_provider(&plugin.provider);
    let valid_type = matches!(item.package_type, 0 | 6) || (is_ext && item.package_type == 16);
    let valid_mod = item.module_name.is_empty()
        || item.module_name == "__PLUGINCODE__"
        || (is_ext && item.module_name == "__EXTENDED__");
    if (!item.package_app_id.is_empty() && item.package_app_id != plugin.provider)
        || item.package_version_type.is_some_and(|ty| ty != 0)
        || !valid_type
        || !valid_mod
    {
        return Err("deliveryIdentity");
    }
    if plugin.inner_version != 0
        && item.app_version != 0
        && plugin.inner_version != item.app_version
    {
        return Err("deliveryVersion");
    }
    if !plugin.md5.is_empty() && !item.md5.is_empty() && !item.md5.eq_ignore_ascii_case(&plugin.md5)
    {
        return Err("deliveryDigest");
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::protocol::{apply_attr_kv, DownloadUrlItem};
    const HOST: &str = "wx0000000000000000";
    const PROVIDER: &str = "wx1111111111111111";
    const OTHER: &str = "wx2222222222222222";
    const DIGEST: &str = "0123456789abcdef0123456789abcdef";

    fn declaration(provider: &str) -> Value {
        json!({"provider":provider,"version":"latest","contexts":[{"type":"isolatedContext"}]})
    }
    fn fixture(entries: Value) -> MiniProgramPackage {
        let config = json!({"gamePlugins":entries}).to_string();
        let raw = MiniProgramPackage::build_plain_wxapkg(&[
            ("/app-config.json", config.as_bytes()),
            ("/game.js", b"void 0"),
        ])
        .unwrap();
        MiniProgramPackage::from_plain_wxapkg(&raw, HOST).unwrap()
    }
    fn pinned() -> MiniProgramMetadata {
        let mut m = MiniProgramMetadata {
            app_id: HOST.into(),
            ..Default::default()
        };
        apply_attr_kv(
            &mut m,
            "WxaAppVersionInfo",
            &json!({
                "AppVersion":5,"VersionMD5":DIGEST,
                "gamePluginList":[{"provider":PROVIDER,"innerVersion":7,"MD5":DIGEST}]
            })
            .to_string(),
        );
        m
    }

    #[test]
    fn missing_plugins_stay_optional_and_are_not_grants() {
        let pkg = fixture(json!({"Display":declaration(PROVIDER),"Helper":declaration(OTHER)}));
        let plan1 = plan(&pkg, None);
        let rows = plan1["plugins"].as_array().unwrap();
        assert_eq!(rows.len(), 2);
        assert!(rows.iter().all(|v| v["state"] == "unresolved"
            && v.get("root").is_none()
            && v["version"] == "latest"
            && v["context"] == "isolatedContext"));
        let m = pinned();
        assert!(m.plugins.is_empty());
        let plan2 = plan(&pkg, Some(&m));
        assert!(plan2["plugins"]
            .as_array()
            .unwrap()
            .iter()
            .any(|row| row["alias"] == "Display" && row["state"] == "missing"));
        let mut wrong = m;
        wrong.app_id = OTHER.into();
        assert_eq!(plan(&pkg, Some(&wrong)), plan1);
        assert!(!plan2.to_string().contains(DIGEST));
    }

    #[test]
    fn bound_entry_and_digest_never_leak_code_into_main_script_list() {
        let mut pkg = fixture(json!({"Display":declaration(PROVIDER)}));
        let mut plugin = MiniProgramPackage {
            app_id: PROVIDER.into(),
            files: Default::default(),
            config: Default::default(),
        };
        let code = b"module.exports = {marker:'test-only'}".to_vec();
        plugin.files.insert(
            "/plugin.json".into(),
            json!({"main":"./lib/init","provider":PROVIDER,"version":"1.1.9"})
                .to_string()
                .into_bytes(),
        );
        plugin.files.insert("/lib/init.js".into(), code.clone());
        plugin
            .files
            .insert("/lib/sub.js".into(), b"void 0".to_vec());
        plugin.files.insert("/img.png".into(), vec![1]);
        pkg.merge_plugin(PROVIDER, plugin);
        let launch = MiniProgramLaunchContext::default();
        let config = crate::runtime::build_official_wx_config_json(&pkg, &launch, None);
        let game = &config["__ltMiniGame"];
        assert_eq!(game["modules"], json!([]));
        assert_eq!(game["sha256"], sha256(b"void 0"));
        let dep = &game["dependencies"]["plugins"][0];
        assert_eq!(dep["root"], roots(PROVIDER)[0]);
        assert_eq!(dep["entry"], "lib/init.js");
        assert_eq!(dep["state"], "available");
        assert_eq!(dep["files"].as_array().unwrap().len(), 2);
        assert_eq!(dep["files"][0]["sha256"], sha256(&code));
        assert!(!config.to_string().contains("test-only"));
        let host = crate::runtime::MiniProgramVirtualHost {
            package: &pkg,
            launch: &launch,
            metadata: None,
        };
        let (mime, asset) = host
            .read_asset(&format!("{}lib/init.js", roots(PROVIDER)[0]))
            .unwrap();
        assert!(mime.starts_with("application/javascript"));
        assert_eq!(asset, code);
    }

    #[test]
    fn game_json_paths_aliases_and_contexts_are_scoped() {
        let raw = MiniProgramPackage::build_plain_wxapkg(&[
            (
                "/game.json",
                json!({"gamePlugins":{"Sample":declaration(PROVIDER)}})
                    .to_string()
                    .as_bytes(),
            ),
            ("/game.js", b"void 0"),
            ("/__plugin__/wx1111111111111111/plugin.js", b"void 0"),
        ])
        .unwrap();
        let mut game = MiniProgramPackage::from_plain_wxapkg(&raw, HOST).unwrap();
        assert_eq!(plan(&game, None)["plugins"][0]["state"], "available");
        game.files.insert(
            format!("{}plugin.js", roots(PROVIDER)[0]),
            b"void 0".to_vec(),
        );
        assert_eq!(plan(&game, None)["plugins"][0]["state"], "invalid");
        let bad = fixture(json!({
            "Alias1":declaration(PROVIDER),"Alias2":declaration(PROVIDER),
            "__proto__":declaration(OTHER), "Wrong":declaration("bad/.."), "Own":declaration(HOST),
            "Unsafe":{"provider":OTHER,"version":"latest","contexts":[{"type":"mainContext"}]},
            "Invalid":{"provider":OTHER,"version":"-1"}
        }));
        assert_eq!(plan(&bad, None), json!({"skipped":7,"plugins":[]}));
        for path in [
            "../file.js",
            "/path.js",
            "ab/../file.js",
            "__dual__/script.js",
            "lib%2fa.js",
            "a.js?x",
            "https://test.invalid/a.js",
        ] {
            assert!(!local_script(path));
        }
    }

    #[test]
    fn rejects_version_provider_path_and_resource_mismatches() {
        let mut pkg = fixture(json!({"Sample":{"provider":PROVIDER,"version":"1.0.1"}}));
        let root = roots(PROVIDER)[0].clone();
        let key = format!("{root}plugin.json");
        pkg.files.insert(format!("{root}index.js"), b"1".to_vec());
        assert_eq!(plan(&pkg, None)["plugins"][0]["state"], "versionMismatch");
        for (meta, state) in [
            (json!({"version":"1.0.0"}), "versionMismatch"),
            (json!({"version":"1.0.1","main":"../game.js"}), "invalid"),
            (json!({"version":"1.0.1","appId":OTHER}), "invalid"),
            (json!({"version":"1.0.1","main":"none"}), "invalid"),
            (json!({"version":"1.0.1","main":"index.js"}), "available"),
        ] {
            pkg.files.insert(key.clone(), meta.to_string().into_bytes());
            assert_eq!(plan(&pkg, None)["plugins"][0]["state"], state);
        }
        for i in 0..MAX_FILES {
            pkg.files
                .insert(format!("{root}extra{i}.js"), b"1".to_vec());
        }
        assert_eq!(plan(&pkg, None)["plugins"][0]["state"], "invalid");
    }

    #[test]
    fn only_matching_current_assignments_can_refresh_legacy_cache() {
        let fresh = pinned();
        let mut old = fresh.clone();
        old.game_plugin_grants = None;
        let encoded = serde_json::to_value(&old).unwrap();
        assert!(encoded.get("gamePluginGrants").is_none());
        let mut current: MiniProgramMetadata = serde_json::from_value(encoded).unwrap();
        for i in 0..3 {
            let mut wrong = fresh.clone();
            match i {
                0 => wrong.app_version += 1,
                1 => wrong.app_id = OTHER.into(),
                _ => wrong.version_md5 = "0".repeat(32),
            }
            assert!(!merge_refresh(&mut current, wrong));
            assert!(current.game_plugin_grants.is_none());
        }
        assert!(merge_refresh(&mut current, fresh));
        let mut d = Declaration {
            name: "Fixture".into(),
            provider: PROVIDER.into(),
            version: "latest".into(),
            isolated: false,
        };
        assert_eq!(grant(&current, &d).unwrap().inner_version, 7);
        d.version = "8".into();
        assert!(grant(&current, &d).is_none());
        d.version = "7".into();
        current.plugins.push(WxaPluginInfo {
            provider: PROVIDER.into(),
            inner_version: 7,
            md5: "a".repeat(32),
            ..Default::default()
        });
        assert!(grant(&current, &d).is_none());
        current.plugins.clear();
        current.game_plugin_grants.as_mut().unwrap()[0].md5.clear();
        assert!(grant(&current, &d).is_none());
    }

    #[test]
    fn provider_assignments_do_not_pollute_ordinary_plugins_or_accept_overflow() {
        let mut meta = pinned();
        apply_attr_kv(&mut meta,"WxaAppVersionInfo",&json!({
            "gamePlugins":{"Main":{"appId":PROVIDER,"innerVersion":"4294967297","md5":DIGEST}},
            "module_list":[{"name":"__APP__","game_plugin_list":[{"appid":OTHER,"innerVersion":"3","md5":DIGEST}]}]
        }).to_string());
        let grants = meta.game_plugin_grants.as_ref().unwrap();
        assert_eq!(grants.len(), 2);
        assert_eq!((grants[0].inner_version, grants[1].inner_version), (0, 3));
        assert!(meta.plugins.is_empty());
        apply_attr_kv(&mut meta, "WxaAppVersionInfo", r#"{"AppVersion":6}"#);
        assert_eq!(meta.game_plugin_grants, Some(vec![]));
    }

    #[test]
    fn plugin_assignment_alternate_keys_preserve_duplicate_and_digest_checks() {
        let mut m = pinned();
        let pkg = fixture(json!({"Game":declaration(PROVIDER)}));
        let item = json!({"pluginId":PROVIDER,"innerVersion":7,"PackageMD5":DIGEST});
        for (key, value) in [
            ("wxapkg_md5", json!("0".repeat(32))),
            ("inner_version", json!(9)),
            ("app_id", json!(OTHER)),
        ] {
            let mut bad = item.clone();
            bad[key] = value;
            apply_attr_kv(
                &mut m,
                "WxaAppVersionInfo",
                &json!({"GamePluginList":[item,bad]}).to_string(),
            );
            assert_eq!(
                plan(&pkg, Some(&m))["plugins"][0]["state"],
                "invalidAssignment"
            );
        }
        apply_attr_kv(
            &mut m,
            "WxaAppVersionInfo",
            &json!({"GamePluginList":[item]}).to_string(),
        );
        assert_eq!(plan(&pkg, Some(&m))["plugins"][0]["state"], "missing");
        assert!(m.plugins.is_empty());
        let alias_only = json!({"gamePlugins":{"Game":{"innerVersion":7,"md5":DIGEST}}});
        apply_attr_kv(&mut m, "WxaAppVersionInfo", &alias_only.to_string());
        assert_eq!(plan(&pkg, Some(&m))["plugins"][0]["state"], "unresolved");
    }

    #[test]
    fn pinned_cache_is_provider_scoped_and_independent_of_other_downloads() {
        let dir = std::env::temp_dir().join(format!(
            "mini_game_plugin_{}_{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        std::fs::create_dir(&dir).unwrap();
        let cache = MiniProgramDiskCache::new(&dir);
        let raw =
            MiniProgramPackage::build_plain_wxapkg(&[("/plugin.js", b"exports.value=1")]).unwrap();
        let mut meta = pinned();
        meta.game_plugin_grants
            .as_mut()
            .unwrap()
            .push(WxaPluginInfo {
                provider: OTHER.into(),
                inner_version: 9,
                md5: hex::encode(wechat_protocol::crypto::md5(&raw)),
                ..Default::default()
            });
        let mut pkg = fixture(json!({"External":declaration(PROVIDER),"Local":declaration(OTHER)}));
        let (deps, _) = declarations(&pkg);
        cache
            .save_package_bytes(OTHER, 9, Some("__PLUGINCODE__"), &raw)
            .unwrap();
        let missing = mount_cached(&deps, &meta, &mut pkg, Some(&cache));
        assert_eq!(missing.len(), 1);
        assert_eq!(missing[0].provider, PROVIDER);
        assert!(has_root(&pkg, &roots(OTHER)[0]));
        assert!(!has_root(&pkg, &roots(PROVIDER)[0]));

        let mut other = fixture(json!({"Local":declaration(OTHER)}));
        let (local, _) = declarations(&other);
        let mut wrong = meta.clone();
        wrong.app_id = PROVIDER.into();
        assert!(mount_cached(&local, &wrong, &mut other, Some(&cache)).is_empty());
        assert!(is_external(&other, &local[0]));
        cache
            .save_package_bytes(OTHER, 9, Some("__PLUGINCODE__"), b"corrupt")
            .unwrap();
        assert_eq!(
            mount_cached(&local, &meta, &mut other, Some(&cache)).len(),
            1
        );
        assert!(is_external(&other, &local[0]));
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn plugin_json_helpers_are_hashed_but_cannot_replace_the_entry() {
        let mut pkg = fixture(json!({"Sample":declaration(PROVIDER)}));
        let base = &roots(PROVIDER)[0];
        pkg.files.insert(
            format!("{base}index.js"),
            b"exports.value=require('./data')".to_vec(),
        );
        pkg.files.insert(format!("{base}data.json"), b"{}".to_vec());
        pkg.files
            .insert(format!("{base}plugin.json"), b"{}".to_vec());
        let row = &plan(&pkg, None)["plugins"][0];
        assert_eq!(row["entry"], "index.js");
        assert_eq!(row["files"].as_array().unwrap().len(), 2);
        assert_eq!(row["files"][0]["sha256"], sha256(b"{}"));
        pkg.files.insert(
            format!("{base}plugin.json"),
            br#"{"main":"data.json"}"#.to_vec(),
        );
        assert_eq!(plan(&pkg, None)["plugins"][0]["state"], "invalid");
    }

    #[test]
    fn delivery_cannot_replace_authenticated_pin_or_return_patch() {
        let plugin = pinned().game_plugin_grants.unwrap().pop().unwrap();
        let valid = DownloadUrlItem {
            url: "https://unit.invalid/plugin".into(),
            app_version: 7,
            module_name: "__PLUGINCODE__".into(),
            package_type: 6,
            md5: DIGEST.to_uppercase(),
            ..Default::default()
        };
        assert!(matching_download(&plugin, &valid));
        for i in 0..8 {
            let mut item = valid.clone();
            match i {
                0 => item.md5 = "a".repeat(32),
                1 => item.is_zstd = true,
                2 => item.is_patch = true,
                3 => item.app_version += 1,
                4 => item.package_type = 2,
                5 => item.module_name = "__APP__".into(),
                6 => item.errcode = 1,
                _ => item.url.clear(),
            }
            assert!(!matching_download(&plugin, &item));
        }
    }

    #[test]
    fn game_json_and_app_config_plugins_key_are_declared_and_scoped() {
        let app_config = json!({
            "plugins": {
                "GameCenter": declaration(PROVIDER),
            }
        })
        .to_string();
        let raw_app = MiniProgramPackage::build_plain_wxapkg(&[
            ("/app-config.json", app_config.as_bytes()),
            ("/game.js", b"void 0"),
            ("/__plugins__/wx1111111111111111/plugin.js", b"void 0"),
        ])
        .unwrap();
        let app_pkg = MiniProgramPackage::from_plain_wxapkg(&raw_app, HOST).unwrap();
        let (decls, skipped) = declarations(&app_pkg);
        assert_eq!(skipped, 0);
        assert_eq!(decls.len(), 1);
        assert_eq!(decls[0].name, "GameCenter");
        assert_eq!(plan(&app_pkg, None)["plugins"][0]["state"], "available");

        let game_json = json!({
            "plugins": {
                "SubPlugin": declaration(OTHER),
            }
        })
        .to_string();
        let raw_game = MiniProgramPackage::build_plain_wxapkg(&[
            ("/game.json", game_json.as_bytes()),
            ("/game.js", b"void 0"),
            ("/__plugin__/wx2222222222222222/plugin.js", b"void 0"),
        ])
        .unwrap();
        let game_pkg = MiniProgramPackage::from_plain_wxapkg(&raw_game, HOST).unwrap();
        assert_eq!(plan(&game_pkg, None)["plugins"][0]["state"], "available");
    }

    #[test]
    fn authenticated_widget_grant_without_version_desc_accepts_semver_declaration() {
        let mut pkg = fixture(json!({"UnityPlugin":{"provider":PROVIDER,"version":"1.2.3"}}));
        let root = roots(PROVIDER)[0].clone();
        pkg.files.insert(format!("{root}plugin.js"), b"void 0".to_vec());
        let meta = pinned();
        assert_eq!(plan(&pkg, Some(&meta))["plugins"][0]["state"], "available");
        pkg.files.insert(
            format!("{root}plugin.json"),
            br#"{"version":"1.2.4","main":"plugin.js"}"#.to_vec(),
        );
        assert_eq!(plan(&pkg, Some(&meta))["plugins"][0]["state"], "available");
        assert_eq!(plan(&pkg, None)["plugins"][0]["state"], "versionMismatch");
    }

    #[test]
    fn declared_extended_libs_detects_weui_from_using_components_without_use_extended_lib() {
        let config = json!({
            "pages": ["pages/index/index"],
            "page": {
                "pages/index/index.html": {
                    "window": {
                        "usingComponents": {
                            "mp-dialog": "miniprogram_npm/weui-miniprogram/half-screen-dialog/half-screen-dialog"
                        }
                    }
                }
            }
        })
        .to_string();
        let raw = MiniProgramPackage::build_plain_wxapkg(&[
            ("/app-config.json", config.as_bytes()),
            ("/app-service.js", b"void 0"),
        ])
        .unwrap();
        let mut pkg = MiniProgramPackage::from_plain_wxapkg(&raw, HOST).unwrap();
        assert_eq!(declared_extended_libs(&pkg), vec!["wxfa43a4a7041a84de"]);

        pkg.files.insert(
            "/miniprogram_npm/weui-miniprogram/half-screen-dialog/half-screen-dialog.js"
                .to_string(),
            b"Component({})".to_vec(),
        );
        assert!(declared_extended_libs(&pkg).is_empty());

        let raw_js = MiniProgramPackage::build_plain_wxapkg(&[
            ("/app-config.json", br#"{"pages":["pages/index/index"]}"#),
            (
                "/appservice.app.js",
                br#"define("components/nav/nav", "miniprogram_npm/weui-miniprogram/navigation-bar/navigation-bar");"#,
            ),
        ])
        .unwrap();
        let pkg_js = MiniProgramPackage::from_plain_wxapkg(&raw_js, HOST).unwrap();
        assert_eq!(declared_extended_libs(&pkg_js), vec!["wxfa43a4a7041a84de"]);
    }
}
