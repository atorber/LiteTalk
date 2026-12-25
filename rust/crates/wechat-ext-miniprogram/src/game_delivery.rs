//! Delivery of optional, platform-assigned game plugins. The disk module name
//! is not a module in the integrated game's request. No provider discovery,
//! alternate account profiles, trial versions, redirects or unverified fallback.
use super::{
    check_download, describe, grant, has_root, is_external, local_asset, roots, valid_digest,
    Declaration, MiniProgramDiskCache, MiniProgramMetadata, MiniProgramPackage, WxaPluginInfo,
};
use crate::{
    crypto::package_digest_matches, rpc_batch_get_download_urls_with_profile,
    rpc_get_wxa_cdn_download_url, CdnDownloadUrlReqSpec, DownloadRequestProfile, DownloadUrlItem,
    DownloadUrlReqSpec,
};
use std::{collections::BTreeMap, time::Duration};
use tokio::time::{timeout_at, Instant};
use url::Url;
use wechat_ext_rpc::ExtensionRpcSession;

const MAX_ARCHIVE: usize = 16 * 1024 * 1024;
type Outcome<T> = Result<T, &'static str>;

pub(super) fn prefix(pin: &WxaPluginInfo) -> Option<&str> {
    let value = pin
        .prefix_path
        .strip_prefix('/')
        .unwrap_or(&pin.prefix_path);
    let value = value.strip_suffix('/').unwrap_or(value);
    if value.is_empty() {
        return pin.prefix_path.is_empty().then_some("");
    }
    if let Some(id) = value
        .strip_prefix("__plugin__/")
        .or_else(|| value.strip_prefix("__plugins__/"))
    {
        return (id == pin.provider).then_some(value);
    }
    (value.len() <= 160
        && local_asset(value)
        && value
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'.' | b'-' | b'_' | b'/'))
        && !value
            .split('/')
            .any(|part| part.starts_with("__") || super::provider_id(part) && part != pin.provider))
    .then_some(value)
}

/// Verify the full package, strip exactly one matching virtual root, then
/// validate the real entry and the complete script manifest before publishing
/// any files to the host. Cache hits and CDN bodies use this same path.
fn install(
    host: &mut MiniProgramPackage,
    dep: &Declaration,
    pin: &WxaPluginInfo,
    raw: &[u8],
) -> Outcome<()> {
    if dep.provider != pin.provider
        || host.app_id == dep.provider
        || !is_external(host, dep)
        || pin.inner_version == 0
        || !valid_digest(&pin.md5)
    {
        return Err("invalidAssignment");
    }
    if raw.is_empty() || raw.len() > MAX_ARCHIVE {
        return Err("limit");
    }
    if !package_digest_matches(raw, Some(&pin.md5)) {
        return Err("digestMismatch");
    }
    let incoming =
        MiniProgramPackage::from_game_plugin(raw, &dep.provider).map_err(|_| "badPackage")?;
    let approved = prefix(pin).ok_or("invalidAssignment")?;
    let mut prefixes = roots(&dep.provider).to_vec();
    let custom = format!("/{approved}/");
    if !approved.is_empty() && !prefixes.contains(&custom) {
        prefixes.push(custom);
    }
    let mut used = prefixes.iter().filter(|root| has_root(&incoming, root));
    let root = used.next().map(String::as_str).unwrap_or("/");
    if used.next().is_some() {
        return Err("badPackage");
    }
    let mut staged = MiniProgramPackage {
        app_id: host.app_id.clone(),
        files: Default::default(),
        config: Default::default(),
    };
    for (path, bytes) in incoming.files {
        let relative = match path.strip_prefix(root) {
            Some(path) => path,
            None if matches!(path.as_str(), "/plugin.json" | "/plugin-config.json") => &path[1..],
            None if path == "/app-config.json" => continue,
            None => return Err("badPackage"),
        };
        if !local_asset(relative) {
            return Err("badPackage");
        }
        if !relative.ends_with(".js") && !relative.ends_with(".json") {
            continue;
        }
        if staged
            .files
            .insert(format!("{}{relative}", prefixes[0]), bytes)
            .is_some()
        {
            return Err("badPackage");
        }
    }
    let meta = MiniProgramMetadata {
        app_id: host.app_id.clone(),
        game_widget_plugins: Some(vec![pin.clone()]),
        ..Default::default()
    };
    if grant(&meta, dep).is_none() {
        return Err("invalidAssignment");
    }
    let plan = describe(&staged, dep, Some(&meta));
    match plan["state"].as_str() {
        Some("available") => {}
        Some("versionMismatch") => return Err("versionMismatch"),
        _ => return Err("badPackage"),
    }
    host.files.append(&mut staged.files);
    Ok(())
}

pub(super) fn mount_disk(
    pkg: &mut MiniProgramPackage,
    dep: &Declaration,
    pin: &WxaPluginInfo,
    cache: Option<&MiniProgramDiskCache>,
) -> bool {
    pin.inner_version != 0
        && valid_digest(&pin.md5)
        && cache
            .and_then(|c| c.game_plugin_bytes(&pin.provider, pin.inner_version, MAX_ARCHIVE))
            .is_some_and(|raw| install(pkg, dep, pin, &raw).is_ok())
}

fn request(dep: &Declaration, pin: &WxaPluginInfo) -> DownloadUrlReqSpec {
    DownloadUrlReqSpec {
        app_id: pin.provider.clone(),
        module_name: None,
        app_version: pin.inner_version,
        package_type: 6,
        version_type: 0,
        // "latest" in game.json is resolved by the host assignment. Once
        // an exact version is pinned we cannot accept a newer response.
        need_latest_version: dep.version == "latest" && pin.inner_version == 0,
        supported_encrypt_version: None,
        username: None,
        need_zstd: false,
        include_uin: false,
        use_real_session_key: false,
    }
}

fn approved_url(value: &str) -> Outcome<Url> {
    let url = Url::parse(value).map_err(|_| "unsafeDelivery")?;
    if value.len() > 8192
        || value.chars().any(char::is_control)
        || url.scheme() != "https"
        || !url.username().is_empty()
        || url.password().is_some()
        || url.port().is_some()
        || url.fragment().is_some()
        || !url.domain().is_some_and(|host| {
            matches!(
                host,
                "wxapp.tc.qq.com"
                    | "wxapp.tc.qq.com.cn"
                    | "wxqcloud.qq.com"
                    | "wxqcloud.qq.com.cn"
                    | "dldir1.qq.com"
                    | "dldir1v6.qq.com"
                    | "servicewechat.com"
                    | "res.wx.qq.com"
            ) || host.ends_with(".wxapp.tc.qq.com")
                || host.ends_with(".wxapp.tc.qq.com.cn")
                || host.ends_with(".wxqcloud.qq.com")
                || host.ends_with(".wxqcloud.qq.com.cn")
                // Plugin package delivery can use the same WXS/GTIMG CDN
                // families as other WeChat downloads. Keep this limited to
                // Tencent-operated domains; an arbitrary host (even a valid
                // HTTPS URL) must not be fetched on a server's instruction.
                || host.ends_with(".wxs.qq.com")
                || host.ends_with(".wxs.qq.com.cn")
                || host.ends_with(".gtimg.com")
                || host.ends_with(".gtimg.cn")
                || host.ends_with(".weixin.qq.com")
                || host.ends_with(".servicewechat.com")
        })
    {
        return Err("unsafeDelivery");
    }
    Ok(url)
}

/// Match by provider, not by array order. An old response without an echo
/// is usable only if an existing pin identifies the bytes unambiguously.
fn resolve(
    pin: &WxaPluginInfo,
    items: &[DownloadUrlItem],
    jobs: &[(Declaration, WxaPluginInfo)],
) -> Outcome<(WxaPluginInfo, Url)> {
    let mut candidates = items.iter().filter(|item| {
        if !item.package_app_id.is_empty() {
            return item.package_app_id == pin.provider;
        }
        if jobs.len() == 1 {
            return true;
        }
        !pin.md5.is_empty()
            && pin.md5.eq_ignore_ascii_case(&item.md5)
            && jobs
                .iter()
                .filter(|(_, p)| p.md5.eq_ignore_ascii_case(&item.md5))
                .count()
                == 1
    });
    let Some(item) = candidates.next() else {
        return Err("noDelivery");
    };
    if candidates.next().is_some() {
        return Err("ambiguousDelivery");
    }
    check_download(pin, item)?;
    if !item.package_app_id.is_empty() && item.package_type != 6 {
        return Err("deliveryIdentity");
    }
    let mut fixed = pin.clone();
    if pin.resolve_latest {
        if item.package_app_id != pin.provider
            || item.package_type != 6
            || item.package_version_type != Some(0)
            || item.app_version == 0
            || !valid_digest(&item.md5)
        {
            return Err("deliveryIncomplete");
        }
        fixed.inner_version = item.app_version;
        fixed.md5 = item.md5.clone();
        fixed.resolve_latest = false;
    }
    if fixed.inner_version == 0 || !valid_digest(&fixed.md5) {
        return Err("invalidAssignment");
    }
    Ok((fixed, approved_url(&item.url)?))
}

async fn body(client: reqwest::Client, url: Url) -> Outcome<Vec<u8>> {
    let mut response = client.get(url).send().await.map_err(|_| "transport")?;
    if response.status() != reqwest::StatusCode::OK {
        return Err("transport");
    }
    if response
        .content_length()
        .is_some_and(|n| n > MAX_ARCHIVE as u64)
    {
        return Err("limit");
    }
    let mut bytes = Vec::new();
    while let Some(chunk) = response.chunk().await.map_err(|_| "transport")? {
        if bytes.len().saturating_add(chunk.len()) > MAX_ARCHIVE {
            return Err("limit");
        }
        bytes.extend_from_slice(&chunk);
    }
    Ok(bytes)
}

fn commit(
    pkg: &mut MiniProgramPackage,
    dep: &Declaration,
    pin: &WxaPluginInfo,
    raw: &[u8],
    cache: Option<&MiniProgramDiskCache>,
) -> Outcome<&'static str> {
    install(pkg, dep, pin, raw)?;
    if let Some(cache) = cache {
        let _ = cache.save_package_bytes(
            &pin.provider,
            pin.inner_version,
            Some("__PLUGINCODE__"),
            raw,
        );
    }
    Ok("download")
}

pub(super) async fn download(
    rpc: &ExtensionRpcSession,
    scene: u32,
    jobs: Vec<(Declaration, WxaPluginInfo)>,
    deadline: Instant,
    pkg: &mut MiniProgramPackage,
    cache: Option<&MiniProgramDiskCache>,
    status: &mut BTreeMap<String, &'static str>,
) {
    if jobs.is_empty() {
        return;
    }
    let specs: Vec<_> = jobs.iter().map(|(d, pin)| request(d, pin)).collect();
    for (_, pin) in &jobs {
        status.insert(pin.provider.clone(), "timeout");
    }
    let profile = DownloadRequestProfile {
        request_source_scene: Some(scene),
        ..Default::default()
    };
    static PLUGIN_CDN_CLIENT: std::sync::OnceLock<reqwest::Client> = std::sync::OnceLock::new();
    let client: Option<&'static reqwest::Client> = if let Some(existing) = PLUGIN_CDN_CLIENT.get() {
        Some(existing)
    } else {
        reqwest::Client::builder()
            .no_proxy()
            .https_only(true)
            .redirect(reqwest::redirect::Policy::none())
            .timeout(Duration::from_secs(12))
            .build()
            .ok()
            .map(|built| PLUGIN_CDN_CLIENT.get_or_init(|| built))
    };
    if let Ok(items) = timeout_at(
        deadline,
        rpc_batch_get_download_urls_with_profile(rpc, &specs, profile),
    )
    .await
    {
        match items {
            Ok(items) => {
                transfer(&jobs, &items, deadline, pkg, cache, status, |url| {
                    let local = client.cloned();
                    async move { body(local.ok_or("transport")?, url).await }
                })
                .await;
            }
            Err(_) => {
                for (_, pin) in &jobs {
                    status.insert(pin.provider.clone(), "deliveryUnavailable");
                }
            }
        }
    } else {
        return;
    }

    // Fallback to CGI 1139 (GetWxaCdnDownloadUrl) for pinned plugins that were
    // not resolved by the batch endpoint.
    let Some(client) = client.cloned() else {
        return;
    };
    for (dep, pin) in &jobs {
        if Instant::now() >= deadline {
            break;
        }
        if pin.resolve_latest || pin.inner_version == 0 || !valid_digest(&pin.md5) {
            continue;
        }
        if matches!(
            status.get(&pin.provider).copied(),
            Some("download" | "cache" | "digestMismatch" | "badPackage" | "versionMismatch" | "limit")
        ) {
            continue;
        }
        let Ok(res) = timeout_at(
            deadline,
            rpc_get_wxa_cdn_download_url(
                rpc,
                CdnDownloadUrlReqSpec {
                    app_id: pin.provider.clone(),
                    app_version: pin.inner_version,
                    version_md5: Some(pin.md5.clone()),
                    package_type: 6,
                    module_name: Some("__PLUGINCODE__".to_string()),
                    scene,
                },
            ),
        )
        .await
        else {
            break;
        };
        match res {
            Ok(res) if res.ret == 0 && !res.url.is_empty() => {
                let code = match approved_url(&res.url) {
                    Ok(url) => match timeout_at(deadline, body(client.clone(), url)).await {
                        Ok(Ok(bytes)) => commit(pkg, dep, pin, &bytes, cache).unwrap_or_else(|e| e),
                        Ok(Err(e)) => e,
                        Err(_) => "timeout",
                    },
                    Err(e) => e,
                };
                status.insert(pin.provider.clone(), code);
            }
            Ok(res) if res.ret != 0 => {
                status.insert(pin.provider.clone(), "denied");
            }
            _ => {}
        }
    }
}

// Keep at most two CDN bodies in flight, and give each sibling the full
// remaining deadline. Dropping the JoinSet cancels any unfinished work.
async fn transfer<F, Fut>(
    jobs: &[(Declaration, WxaPluginInfo)],
    items: &[DownloadUrlItem],
    deadline: Instant,
    pkg: &mut MiniProgramPackage,
    cache: Option<&MiniProgramDiskCache>,
    status: &mut BTreeMap<String, &'static str>,
    fetch: F,
) where
    F: Fn(Url) -> Fut,
    Fut: std::future::Future<Output = Outcome<Vec<u8>>> + Send + 'static,
{
    let mut queue = Vec::new();
    for (dep, pin) in jobs {
        if Instant::now() >= deadline {
            return;
        }
        let (fixed, url) = match resolve(pin, items, jobs) {
            Ok(value) => value,
            Err(code) => {
                status.insert(pin.provider.clone(), code);
                continue;
            }
        };
        // A newly resolved latest version may already be cached. Revalidate
        // against this response, never pick the greatest local version.
        if pin.resolve_latest && mount_disk(pkg, dep, &fixed, cache) {
            status.insert(pin.provider.clone(), "cache");
        } else {
            queue.push((dep.clone(), fixed, url));
        }
    }
    let mut queue = queue.into_iter();
    let mut transfers = tokio::task::JoinSet::new();
    while Instant::now() < deadline {
        while transfers.len() < 2 {
            let Some((dep, pin, url)) = queue.next() else {
                break;
            };
            let request = fetch(url);
            transfers.spawn(async move { (dep, pin, request.await) });
        }
        let Ok(Some(result)) = timeout_at(deadline, transfers.join_next()).await else {
            break;
        };
        if let Ok((d, pin, bytes)) = result {
            let code = bytes
                .and_then(|b| commit(pkg, &d, &pin, &b, cache))
                .unwrap_or_else(|e| e);
            status.insert(pin.provider, code);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::super::{declarations, host_verified, merge_refresh, mount_cached, plan};
    use super::*;
    use crate::protocol::{
        apply_attr_kv, decode_batch_get_download_url_response,
        encode_batch_get_download_url_requests_with_profile,
    };
    use serde_json::json;
    use wechat_protocol::protobuf as p;

    const HOST: &str = "wx0000000000000000";
    const CENTER: &str = "wx1111111111111111";
    const COMMON: &str = "wx2222222222222222";
    const URL: &str = "https://wxapp.tc.qq.com/fixture?test=1";
    fn digest(bytes: &[u8]) -> String {
        hex::encode(wechat_protocol::crypto::md5(bytes))
    }

    fn package(entries: &[(&str, &[u8])]) -> Vec<u8> {
        MiniProgramPackage::build_plain_wxapkg(entries).unwrap()
    }
    fn game() -> Vec<u8> {
        let declaration = |id| {
            json!({"provider":id, "version":"latest",
            "contexts":[{"type":"isolatedContext"}]})
        };
        let config = json!({"gamePlugins":{"MiniGameCenter":declaration(CENTER),
            "MiniGameCommon":declaration(COMMON)}})
        .to_string();
        package(&[
            ("/app-config.json", config.as_bytes()),
            ("/game.js", b"void 0;"),
        ])
    }
    fn archive() -> Vec<u8> {
        package(&[
            (
                "/plugin.json",
                br#"{"main":"./addon/src/start","version":"2.0.0"}"#,
            ),
            ("/addon/src/start.js", b"exports.default=class{}"),
            ("/addon/src/data.json", b"{}"),
        ])
    }
    fn metadata(raw: &[u8], center: &[u8]) -> MiniProgramMetadata {
        let mut meta = MiniProgramMetadata::default();
        apply_attr_kv(
            &mut meta,
            "WxaAppInfo",
            &json!({"AppServiceType":4,"AppID":HOST}).to_string(),
        );
        apply_attr_kv(&mut meta, "WxaAppVersionInfo", &json!({"AppVersion":42,"widget_list":[
            {"package_type":12,"wxapkg_md5":digest(b"other"),"separated_plugin_list":[
                {"plugin_id":CENTER,"inner_version":9,"md5":digest(b"wrong")}]},
            {"package_type":22,"wxapkg_md5":digest(raw),"separated_plugin_list":[
                {"plugin_id":CENTER,"inner_version":17,"md5":digest(center),"prefix_path":"addon",
                 "contexts":[1],"version_desc":"2.0.0"},
                {"plugin_id":COMMON,"inner_version":0,"auto_update":1,
                 "prefix_path":"__plugin__/wx2222222222222222","contexts":[1]}]}
        ]}).to_string());
        meta
    }
    fn echo(id: &str, version: u64, hash: &str) -> Vec<u8> {
        let package =
            p::message(&[p::bytes(1, id.as_bytes()), p::uint(4, 6), p::uint(5, 0)]).unwrap();
        let url = format!("{URL}&provider={id}");
        let item = p::message(&[
            p::uint(1, 0),
            p::bytes(2, url.as_bytes()),
            p::bytes(3, hash.as_bytes()),
            p::uint(4, 211898),
            p::uint(5, version),
            p::bytes(20, &package),
        ])
        .unwrap();
        p::bytes(2, &item)
    }
    fn reply(fields: Vec<Vec<u8>>) -> Vec<u8> {
        let base = p::message(&[p::uint(1, 0)]).unwrap();
        let mut all = vec![p::bytes(1, &base)];
        all.extend(fields);
        p::message(&all).unwrap()
    }

    #[test]
    fn game_widget_latest_pair_resolves_out_of_order_and_reopens_verified_cache() {
        let raw = game();
        let center = archive();
        let common = package(&[(
            "/__plugin__/wx2222222222222222/plugin.js",
            b"exports.default=()=>({})",
        )]);
        let mut meta = metadata(&raw, &center);
        assert_eq!(meta.app_service_type, Some(4));
        assert!(meta.plugins.is_empty());
        assert_eq!(meta.game_widget_plugins.as_ref().unwrap().len(), 2);
        assert_eq!(crate::lookup_main_md5(&meta), Some(digest(&raw)));
        assert!(host_verified(&meta, &raw));
        assert!(!host_verified(&meta, b"changed"));
        let mut pkg = MiniProgramPackage::from_raw_wxapkg(&raw, HOST).unwrap();
        let (deps, skipped) = declarations(&pkg);
        assert_eq!(skipped, 0);
        let jobs: Vec<_> = deps
            .iter()
            .map(|dep| (dep.clone(), grant(&meta, dep).unwrap().clone()))
            .collect();
        assert_eq!(jobs.len(), 2);
        let specs: Vec<_> = jobs.iter().map(|(d, pin)| request(d, pin)).collect();
        let req = encode_batch_get_download_url_requests_with_profile(
            &crate::tests::sample_account(),
            &specs,
            &DownloadRequestProfile::default(),
        )
        .unwrap();
        let outer = p::decode(&req).unwrap();
        let mut providers = Vec::new();
        for field in outer.iter().filter(|f| f.number == 2) {
            let p::Value::Bytes(data) = &field.value else {
                panic!()
            };
            let item = p::decode(data).unwrap();
            let info = p::decode(p::optional_data(&item, 1).unwrap().unwrap()).unwrap();
            assert!(p::optional_data(&info, 3).unwrap().is_none());
            assert!(matches!(
                p::optional(&info, 4).unwrap(),
                Some(p::Value::Varint(6))
            ));
            assert!(matches!(
                p::optional(&info, 5).unwrap(),
                Some(p::Value::Varint(0))
            ));
            let id = std::str::from_utf8(p::optional_data(&info, 1).unwrap().unwrap()).unwrap();
            let expected = if id == CENTER { 17 } else { 0 };
            assert_eq!(p::scalar(&item, 5).unwrap(), u64::from(expected == 0));
            assert!(
                matches!(p::optional(&item,4).unwrap(), Some(p::Value::Varint(n)) if *n == expected)
            );
            providers.push(id.to_owned());
        }
        assert_eq!(providers, vec![CENTER, COMMON]);
        let items = decode_batch_get_download_url_response(&reply(vec![
            echo(COMMON, 8, &digest(&common)),
            echo(CENTER, 17, &digest(&center)),
        ]))
        .unwrap();
        let dir = std::env::temp_dir().join(format!(
            "mp_delivery_{}_{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        std::fs::create_dir(&dir).unwrap();
        let cache = MiniProgramDiskCache::new(&dir);
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_time()
            .build()
            .unwrap();
        runtime.block_on(transfer(
            &jobs,
            &items,
            Instant::now() + Duration::from_secs(2),
            &mut pkg,
            Some(&cache),
            &mut meta.game_plugin_status,
            |url| {
                let bytes = if url.as_str().ends_with(CENTER) {
                    center.clone()
                } else {
                    common.clone()
                };
                async move { Ok(bytes) }
            },
        ));
        let rows = plan(&pkg, Some(&meta))["plugins"]
            .as_array()
            .unwrap()
            .clone();
        assert_eq!(rows[0]["entry"], "src/start.js");
        assert_eq!(rows[0]["mount"], "addon");
        assert_eq!(rows[1]["entry"], "plugin.js");
        assert!(rows
            .iter()
            .all(|r| r["state"] == "available" && r["delivery"] == "download"));
        let config =
            crate::runtime::build_official_wx_config_json(&pkg, &Default::default(), Some(&meta));
        assert_eq!(config["__ltMiniGame"]["modules"], json!([]));
        assert_eq!(
            config["__ltMiniGame"]["dependencies"]["plugins"],
            json!(rows)
        );
        assert!(!config.to_string().contains("exports.default"));
        assert!(!config.to_string().contains("wxapp.tc"));
        cache.save_attr(&meta).unwrap();
        let reloaded = cache.load_attr(Some(HOST), None).unwrap().metadata;
        assert!(reloaded.game_plugin_status.is_empty());
        let mut again = MiniProgramPackage::from_raw_wxapkg(&raw, HOST).unwrap();
        let missing = mount_cached(&deps, &reloaded, &mut again, Some(&cache));
        assert_eq!(
            missing.len(),
            1,
            "a dynamic grant must obtain a current exact pin"
        );
        assert_eq!(missing[0].provider, COMMON);
        let (verified, _) = resolve(missing[0], &items, &jobs).unwrap();
        assert!(mount_disk(&mut again, &deps[1], &verified, Some(&cache)));
        assert_eq!(pkg.files, again.files);
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn game_delivery_timeout_does_not_drop_a_verified_sibling_or_run_after_deadline() {
        let raw = game();
        let center = archive();
        let common = package(&[("/index.js", b"void 0;")]);
        let mut pkg = MiniProgramPackage::from_raw_wxapkg(&raw, HOST).unwrap();
        let mut meta = metadata(&raw, &center);
        let jobs: Vec<_> = declarations(&pkg)
            .0
            .into_iter()
            .map(|d| {
                let pin = grant(&meta, &d).unwrap().clone();
                (d, pin)
            })
            .collect();
        let items = decode_batch_get_download_url_response(&reply(vec![
            echo(COMMON, 8, &digest(&common)),
            echo(CENTER, 17, &digest(&center)),
        ]))
        .unwrap();
        for (_, pin) in &jobs {
            meta.game_plugin_status
                .insert(pin.provider.clone(), "timeout");
        }
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_time()
            .build()
            .unwrap();
        runtime.block_on(transfer(
            &jobs,
            &items,
            Instant::now() + Duration::from_millis(100),
            &mut pkg,
            None,
            &mut meta.game_plugin_status,
            |url| {
                let ready = common.clone();
                async move {
                    if url.as_str().ends_with(CENTER) {
                        return std::future::pending().await;
                    }
                    Ok(ready)
                }
            },
        ));
        let status = plan(&pkg, Some(&meta));
        assert_eq!(status["plugins"][0]["state"], "timeout");
        assert_eq!(status["plugins"][1]["state"], "available");
        assert_eq!(status["plugins"][1]["delivery"], "download");
        assert!(!has_root(&pkg, &roots(CENTER)[0]));
        runtime.block_on(transfer(
            &jobs,
            &items,
            Instant::now(),
            &mut pkg,
            None,
            &mut meta.game_plugin_status,
            |_| async { panic!("must not make a request after deadline") },
        ));
    }

    #[test]
    fn legacy_empty_game_catalog_requires_same_release_and_explicit_current_revocation() {
        let raw = game();
        let fresh = metadata(&raw, &archive());
        let mut old = serde_json::to_value(&fresh).unwrap();
        old.as_object_mut().unwrap().remove("gameWidgetPlugins");
        assert_eq!(old["gamePluginGrants"], json!([]));
        let mut current: MiniProgramMetadata = serde_json::from_value(old).unwrap();
        assert!(current.game_widget_plugins.is_none());
        let mut different = fresh.clone();
        different.widgets[1].md5 = digest(b"wrong");
        assert!(!merge_refresh(&mut current, different));
        different = fresh.clone();
        different.app_version = 43;
        assert!(!merge_refresh(&mut current, different));
        assert!(merge_refresh(&mut current, fresh));
        let pkg = MiniProgramPackage::from_raw_wxapkg(&raw, HOST).unwrap();
        let dep = declarations(&pkg).0.remove(0);
        assert!(grant(&current, &dep).is_some());
        apply_attr_kv(
            &mut current,
            "WxaAppVersionInfo",
            &json!({"AppVersion":42,"widget_list":[{"package_type":22,"wxapkg_md5":digest(&raw),
                "separated_plugin_list":[]}]})
            .to_string(),
        );
        assert_eq!(current.game_widget_plugins, Some(vec![]));
        assert!(grant(&current, &dep).is_none());
        assert_eq!(
            plan(&pkg, Some(&current))["plugins"][0]["state"],
            "unresolved"
        );
    }

    #[test]
    fn game_widget_rejects_conflicts_wrong_context_wrong_service_and_implicit_slots() {
        let raw = game();
        let pkg = MiniProgramPackage::from_raw_wxapkg(&raw, HOST).unwrap();
        let dep = declarations(&pkg).0.remove(0);
        let mut meta = metadata(&raw, &archive());
        let assign = |meta: &mut MiniProgramMetadata, rows: serde_json::Value| {
            apply_attr_kv(meta,"WxaAppVersionInfo",&json!({"AppVersion":42,
                "widget_list":[{"package_type":22,"wxapkg_md5":digest(&raw),"separated_plugin_list":rows}]}).to_string())
        };
        meta.app_service_type = Some(1);
        assert!(grant(&meta, &dep).is_none());
        assert!(!host_verified(&meta, &raw));
        meta.app_service_type = Some(19);
        let good = json!({"plugin_id":CENTER,"inner_version":3,"md5":digest(b"verified")});
        for bad in [
            json!({"plugin_id":CENTER,"inner_version":0}),
            json!({"plugin_id":CENTER,"auto_update":1}),
            json!({"plugin_id":CENTER,"inner_version":"4294967296","auto_update":1}),
            json!({"plugin_id":CENTER,"inner_version":0,"auto_update":true,"md5":"bad"}),
            json!({"plugin_id":CENTER,"inner_version":3,"md5":digest(b"x"),"contexts":["isolatedContext"]}),
            json!({"plugin_id":CENTER,"inner_version":3,"md5":digest(b"x"),"prefix_path":"../game"}),
            json!({"plugin_id":CENTER,"inner_version":3,"md5":digest(b"x"),"prefix_path":format!("__plugins__/{COMMON}")}),
            json!({"plugin_id":CENTER,"provider":COMMON,"inner_version":3,"md5":digest(b"x")}),
        ] {
            assign(&mut meta, json!([bad]));
            assert!(grant(&meta, &dep).is_none(), "{bad}");
        }
        assign(
            &mut meta,
            json!([good,{"plugin_id":CENTER,"inner_version":3,"md5":digest(b"conflict")}]),
        );
        assert!(grant(&meta, &dep).is_none());
        let widget =
            json!({"packageType":"22","wxapkg_md5":digest(&raw),"separatedPluginList":[good]});
        apply_attr_kv(
            &mut meta,
            "WxaAppVersionInfo",
            &json!({"AppVersion":42,
            "module_list":[{"name":"optional","widget_list":[widget]}]})
            .to_string(),
        );
        assert!(grant(&meta, &dep).is_none());
        apply_attr_kv(
            &mut meta,
            "WxaAppVersionInfo",
            &json!({"AppVersion":42,
            "module_list":[{"name":"__APP__","widget_list":[widget]}]})
            .to_string(),
        );
        let fixed = grant(&meta, &dep).unwrap();
        let mut numeric = dep.clone();
        numeric.version = "3".into();
        assert!(!request(&numeric, fixed).need_latest_version);
        assert_eq!(fixed.inner_version, 3);
    }

    #[test]
    fn game_delivery_denials_and_uncertain_or_noncanonical_echo_never_reach_download() {
        let raw = game();
        let pkg = MiniProgramPackage::from_raw_wxapkg(&raw, HOST).unwrap();
        let meta = metadata(&raw, &archive());
        let jobs: Vec<_> = declarations(&pkg)
            .0
            .into_iter()
            .map(|d| {
                let pin = grant(&meta, &d).unwrap().clone();
                (d, pin)
            })
            .collect();
        let center = &jobs[0].1;
        let common = &jobs[1].1;
        let confirmed =
            decode_batch_get_download_url_response(&reply(vec![echo(COMMON, 8, &digest(b"c"))]))
                .unwrap()
                .remove(0);
        for change in 0..10 {
            let mut bad = confirmed.clone();
            match change {
                0 => bad.errcode = 1,
                1 => bad.app_version = 0,
                2 => bad.md5.clear(),
                3 => bad.package_app_id = CENTER.to_owned(),
                4 => bad.package_version_type = Some(1),
                5 => bad.package_type = 4,
                6 => bad.is_patch = true,
                7 => bad.is_zstd = true,
                8 => bad.package_version_type = None,
                _ => bad.module_name = "__APP__".into(),
            }
            let reason = match change {
                0 => "denied",
                1 | 2 | 8 => "deliveryIncomplete",
                3 => "noDelivery",
                6 | 7 => "deliveryEncoding",
                _ => "deliveryIdentity",
            };
            assert_eq!(resolve(common, &[bad], &jobs).unwrap_err(), reason);
        }
        assert!(resolve(common, &[confirmed.clone(), confirmed], &jobs).is_err());
        let pin_only = DownloadUrlItem {
            url: URL.into(),
            ..Default::default()
        };
        assert!(resolve(center, std::slice::from_ref(&pin_only), &jobs).is_err());
        assert!(resolve(center, &[pin_only], &jobs[..1]).is_ok());
        let swapped = decode_batch_get_download_url_response(&reply(vec![echo(
            CENTER,
            17,
            &digest(b"other"),
        )]))
        .unwrap();
        assert_eq!(
            resolve(center, &swapped, &jobs).unwrap_err(),
            "deliveryDigest"
        );
        let other =
            decode_batch_get_download_url_response(&reply(vec![echo(CENTER, 18, &center.md5)]))
                .unwrap();
        assert_eq!(
            resolve(center, &other, &jobs).unwrap_err(),
            "deliveryVersion"
        );
        assert!(decode_batch_get_download_url_response(&reply(vec![echo(
            COMMON,
            1u64 << 32,
            "x"
        )]))
        .is_err());
        for url in [
            "http://wxapp.tc.qq.com/x",
            "http://launchwxacode.wxqcloud.qq.com.cn/a",
            "https://user@wxapp.tc.qq.com/a",
            "https://127.0.0.1/x",
            "https://wxapp.tc.qq.com.invalid/a",
            "https://evil.wxqcloud.qq.com.cn.invalid/a",
            "https://wxapp.tc.qq.com:8443/a",
            "file:///x",
            "https://wxapp.tc.qq.com/a#b",
        ] {
            assert!(approved_url(url).is_err());
        }
        for url in [
            "https://wxa.wxs.qq.com/wxadown/wxapkg/fixture.wxapkg",
            "https://wx.gtimg.com/fixture.wxapkg",
            "https://launchwxacode.wxqcloud.qq.com.cn/weapp/release_encrypt/fixture.wxapkg",
            "https://cdn.wxapp.tc.qq.com.cn/fixture.wxapkg",
        ] {
            assert!(approved_url(url).is_ok(), "{url}");
        }
    }

    #[test]
    fn game_delivery_version_field_cannot_be_substituted_by_field_four() {
        let raw = game();
        let host = MiniProgramPackage::from_raw_wxapkg(&raw, HOST).unwrap();
        let metadata = metadata(&raw, &archive());
        let (deps, _) = declarations(&host);
        let mut pin = grant(&metadata, &deps[1]).unwrap().clone();
        assert!(pin.resolve_latest);
        let echo_pkg =
            p::message(&[p::bytes(1, COMMON.as_bytes()), p::uint(4, 6), p::uint(5, 0)]).unwrap();
        let response = |version: Option<u64>| {
            let mut row = vec![
                p::uint(1, 0),
                p::bytes(2, URL.as_bytes()),
                p::bytes(3, digest(b"common").as_bytes()),
                p::uint(4, 65),
                p::bytes(20, &echo_pkg),
            ];
            if let Some(version) = version {
                row.push(p::uint(5, version));
            }
            let body = p::message(&row).unwrap();
            decode_batch_get_download_url_response(&reply(vec![p::bytes(2, &body)])).unwrap()
        };
        let jobs = vec![(deps[1].clone(), pin.clone())];
        assert_eq!(
            resolve(&pin, &response(None), &jobs).unwrap_err(),
            "deliveryIncomplete"
        );
        let items = response(Some(67));
        let (resolved, _) = resolve(&pin, &items, &jobs).unwrap();
        assert_eq!(resolved.inner_version, 67);
        assert!(!resolved.resolve_latest);
        assert_eq!(resolved.md5, digest(b"common"));
        // A nonzero assigned version still wins over "latest" on the declaration.
        pin.inner_version = 65;
        assert!(!request(&deps[1], &pin).need_latest_version);
        assert_eq!(resolve(&pin, &items, &jobs).unwrap_err(), "deliveryVersion");
    }

    #[test]
    fn compiled_game_plugin_binds_logical_main_to_one_verified_provider_bundle() {
        let raw = game();
        let mut pkg = MiniProgramPackage::from_raw_wxapkg(&raw, HOST).unwrap();
        let dep = declarations(&pkg).0.remove(0);
        let manifest = br#"{"main":"index.js"}"#;
        let code = br#"define("__plugin__/wx1111111111111111/index.js",function(require,module,exports){exports.ready=true})"#;
        let bundle = package(&[
            ("/plugin.json", manifest),
            ("/plugin.js", code),
            ("/index.js.LICENSE.txt", b"fixture"),
        ]);
        let meta = metadata(&raw, &bundle);
        let mut pin = grant(&meta, &dep).unwrap().clone();
        let before = pkg.files.clone();
        let duplicate = [code.as_slice(), b";", code.as_slice()].concat();
        for invalid in [
            package(&[
                ("/plugin.json", manifest),
                ("/plugin.js", b"exports.ready=true"),
            ]),
            package(&[
                ("/plugin.json", manifest),
                (
                    "/plugin.js",
                    br#"define("__plugin__/wx2222222222222222/index.js",function(){})"#,
                ),
            ]),
            package(&[("/plugin.json", manifest), ("/plugin.js", &duplicate)]),
            package(&[
                ("/plugin.json", manifest),
                ("/plugin.js", code),
                ("/helper.js", b"void 0"),
            ]),
            package(&[
                ("/plugin.json", br#"{"main":"other.js"}"#),
                ("/plugin.js", code),
            ]),
        ] {
            pin.md5 = digest(&invalid);
            assert_eq!(install(&mut pkg, &dep, &pin, &invalid), Err("badPackage"));
            assert_eq!(pkg.files, before);
        }
        pin.md5 = digest(&bundle);
        install(&mut pkg, &dep, &pin, &bundle).unwrap();
        let row = &plan(&pkg, Some(&meta))["plugins"][0];
        assert_eq!(row["state"], "available");
        assert_eq!(row["entry"], "plugin.js");
        assert_eq!(row["moduleEntry"], "index.js");
        assert_eq!(row["files"].as_array().unwrap().len(), 1);
        assert_eq!(row["files"][0]["sha256"], super::super::sha256(code));
        assert!(!row.to_string().contains("exports.ready"));
    }

    #[test]
    fn game_delivery_rejects_cross_mounts_shadowing_duplicates_and_overwritten_entry() {
        let raw = game();
        let mut pkg = MiniProgramPackage::from_raw_wxapkg(&raw, HOST).unwrap();
        let dep = declarations(&pkg).0.remove(0);
        let meta = metadata(&raw, &archive());
        let mut pin = grant(&meta, &dep).unwrap().clone();
        let before = pkg.files.clone();
        assert_eq!(
            install(&mut pkg, &dep, &pin, b"changed"),
            Err("digestMismatch")
        );
        for bad in [
            package(&[("/__plugin__/wx2222222222222222/index.js", b"void 0;")]),
            package(&[("/addon/index.js", b"a"), ("/index.js", b"b")]),
            package(&[
                ("/plugin.json", br#"{"main":"../game.js"}"#),
                ("/index.js", b"void 0;"),
            ]),
            package(&[("/index.js", b"one"), ("/index.js", b"two")]),
            package(&[("/index.js", b"a"), ("/../main.js", b"b")]),
            package(&[("/addon/data.json", b"{}")]),
        ] {
            pin.md5 = digest(&bad);
            assert!(install(&mut pkg, &dep, &pin, &bad).is_err());
            assert_eq!(pkg.files, before);
        }
    }
}
