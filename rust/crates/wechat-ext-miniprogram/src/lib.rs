//! Cross-platform WeChat Mini Program runner:
//! - `.wxapkg` `V1MMWX` decryptor & container unpacker
//! - Verified WeChat WXA CGI protocol client (`wxaattrsync`, `launchwxaapp`, `batchgetwxadownloadurl`,
//!   `js-login`, `js-authorize`, `js-operatewxdata`, `js-refreshsession`, `getwxausagerecord`)
//! - Launch context extraction from Chat (`<weappinfo>`) and Moments (`<weappInfo>`)
//! - Cross-platform WebView JS runtime (`$gwx`, `setCssToHead`, `WeixinJSBridge`, `App`/`Page`/`wx.*`)

pub mod cache;
pub mod crypto;
pub mod demo_pkg;
mod game_plugins;
pub mod game_resources;
pub mod launch;
pub mod protocol;
pub mod publiclib;
pub mod runtime;
pub mod wxapkg;

#[cfg(test)]
mod tests;

pub use cache::{CachedWxaAttr, MiniProgramDiskCache};
pub use launch::{scene, MiniProgramLaunchContext, MiniProgramReferrerInfo};
use protocol::is_integrated_package_type;
pub use protocol::rpc_get_runtime_session;
pub use protocol::{
    decode_wxa_attr_sync_response_merging, download_wxapkg_from_cdn,
    download_wxapkg_from_cdn_with_progress, encode_js_get_user_wx_phone_request, encode_js_get_user_wx_phone_request_with_profile,
    encode_wxa_attr_sync_request_with_version, mask_mobile_number, rpc_batch_get_download_urls,
    rpc_batch_get_download_urls_with_client_version, rpc_batch_get_download_urls_with_profile,
    rpc_batch_wxa_attr_sync, rpc_check_short_link, rpc_get_wxa_cdn_download_url,
    rpc_get_wxa_usage_record, rpc_js_authorize, rpc_js_authorize_confirm, rpc_js_get_user_wx_phone,
    rpc_js_get_user_wx_phone_ex, rpc_js_login, rpc_js_operate_wx_data, rpc_js_refresh_session,
    rpc_jsapi_preverify, rpc_launch_business_wxaapp, rpc_launch_wxa_app,
    rpc_update_wxa_usage_record, rpc_wxa_attr_sync,
    rpc_wxa_attr_sync_incremental, rpc_wxa_get_auth_info, BatchWxaAttrSyncReqItem,
    CdnDownloadUrlReqSpec, CdnDownloadUrlResult, CheckShortLinkResult, DownloadRequestProfile,
    DownloadUrlItem, DownloadUrlReqSpec, H5AuthSession, H5ExtTransferReply, JsApiPreVerifyResult,
    JsAuthorizeResult, JsLoginResult, JsOperateWxDataResult, JsRefreshSessionResult,
    LaunchActionResult, LaunchBusinessWxaappResult, MiniProgramMetadata, MiniProgramSearchItem,
    MiniProgramSearchPage,
    SessionKeyMode, TransferCgiRoute, WxaAuthItem, WxaGetAuthInfoResult, WxaModuleInfo,
    WxaPluginInfo, WxaUsageRecordItem, WxaUsageRecordList, WxaWidgetInfo, CGI_ACCOUNT_SUG_SEARCH,
    CGI_ACCOUNT_WEB_SEARCH, CGI_BATCH_WXA_ATTR_SYNC, CGI_GET_RUNTIME_SESSION, CGI_H5_AUTH,
    CGI_H5_EXT_TRANSFER, CGI_JSAPI_PREVERIFY, CGI_JS_GET_USER_WX_PHONE, CGI_LAUNCH_BIZ_WXA_APP,
    CGI_MM_PC_WEB_SEARCH,
    CGI_SEARCH_SUGGESTION, CGI_UPDATE_WXA_USAGE_RECORD, CGI_WEAPP_SUG_SEARCH,
    CGI_WXA_CHECK_SHORT_LINK, H5_TRANSFER_CONTROL_DEFAULT, PATH_ACCOUNT_SUG_SEARCH,
    PATH_ACCOUNT_WEB_SEARCH, PATH_GET_RUNTIME_SESSION, PATH_JS_GET_USER_WX_PHONE,
    PATH_MM_PC_WEB_SEARCH, PATH_SEARCH_SUGGESTION, PATH_WEAPP_SUG_SEARCH,
    WXA_ANDROID_CLIENT_VERSION, WXA_IMAC_PLUGIN_CLIENT_VERSION, WXA_IOS_CLIENT_VERSION,
    WXA_MAC_CLIENT_VERSION, WXA_MAC_DEVICE_TYPE, WXA_RUNTIME_APP_ID, WXA_SEARCH_BUSINESS_TYPE,
    WXA_SEARCH_SCENE_S1S_VERTICAL, WXA_SEARCH_SCENE_WXAPP,
};
pub use publiclib::{read_public_lib_file, PUBLIC_LIB_UPDATE_TIME, PUBLIC_LIB_VERSION};
pub use runtime::{
    build_boot_html, build_dual_web_harness_html, build_official_wx_config_json,
    build_wx_config_json, collect_dual_page_scripts, serve_loopback_once_ready,
    MiniProgramVirtualHost, RUNTIME_JS,
};
pub use wxapkg::{
    mime_type_for_path, normalize_asset_path, normalize_route, AppConfig, MiniProgramPackage,
};

use anyhow::{ensure, Result};
use base64::{engine::general_purpose::STANDARD, Engine};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use wechat_ext_rpc::ExtensionRpcSession;

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct MiniProgramLaunchProgress {
    pub stage: String,
    pub message: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub fraction: Option<f64>,
    #[serde(default)]
    pub downloaded_bytes: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub total_bytes: Option<u64>,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub package_label: String,
    #[serde(default)]
    pub logs: Vec<String>,
}

const MAX_LAUNCH_PROGRESS_LOGS: usize = 200;

#[derive(Clone)]
pub struct LaunchProgressTracker {
    state: std::sync::Arc<std::sync::Mutex<MiniProgramLaunchProgress>>,
    started: std::time::Instant,
}

impl Default for LaunchProgressTracker {
    fn default() -> Self {
        Self::new()
    }
}

impl LaunchProgressTracker {
    pub fn new() -> Self {
        Self {
            state: std::sync::Arc::new(std::sync::Mutex::new(MiniProgramLaunchProgress {
                stage: "init".to_string(),
                message: "正在准备启动小程序…".to_string(),
                fraction: None,
                downloaded_bytes: 0,
                total_bytes: None,
                package_label: String::new(),
                logs: Vec::new(),
            })),
            started: std::time::Instant::now(),
        }
    }

    pub fn set_stage(
        &self,
        stage: &str,
        message: impl Into<String>,
        fraction: Option<f64>,
        package_label: Option<&str>,
    ) {
        let message = message.into();
        if let Ok(mut guard) = self.state.lock() {
            guard.stage = stage.to_string();
            guard.message = message;
            guard.fraction = fraction.map(|f| f.clamp(0.0, 1.0));
            if let Some(label) = package_label {
                guard.package_label = label.to_string();
            }
        }
    }

    pub fn update_download(&self, package_label: &str, downloaded: u64, total: Option<u64>) {
        if let Ok(mut guard) = self.state.lock() {
            guard.stage = "downloading".to_string();
            guard.package_label = package_label.to_string();
            guard.downloaded_bytes = downloaded;
            guard.total_bytes = total;
            guard.fraction = total
                .filter(|&t| t > 0)
                .map(|t| (downloaded as f64 / t as f64).clamp(0.0, 0.99));
        }
    }

    pub fn log(&self, stage: &str, detail: impl AsRef<str>) {
        let elapsed_ms = self.started.elapsed().as_millis();
        let line = format!("[+{elapsed_ms}ms] [{stage}] {}", detail.as_ref());
        if let Ok(mut guard) = self.state.lock() {
            if guard.logs.len() >= MAX_LAUNCH_PROGRESS_LOGS {
                guard.logs.remove(0);
            }
            guard.logs.push(line);
        }
    }

    pub fn snapshot(&self) -> MiniProgramLaunchProgress {
        self.state
            .lock()
            .map(|g| g.clone())
            .unwrap_or_default()
    }
}

fn sanitize_url_for_log(raw: &str) -> String {
    url::Url::parse(raw)
        .map(|u| format!("{}://{}{}", u.scheme(), u.host_str().unwrap_or("?"), u.path()))
        .unwrap_or_else(|_| "<invalid-url>".to_string())
}

/// Decoded payload returned to `bindgetphonenumber` / `bindgetrealtimephonenumber`.
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct PhoneAuthPayload {
    pub code: String,
    pub encrypted_data: String,
    pub iv: String,
    pub cloud_id: String,
}

impl PhoneAuthPayload {
    fn usable(&self) -> bool {
        !self.code.trim().is_empty() || (!self.encrypted_data.is_empty() && !self.iv.is_empty())
    }

    fn into_reply(self) -> BridgeInvokeResult {
        if self.usable() {
            BridgeInvokeResult::ok(payload_to_event_detail(&self))
        } else {
            BridgeInvokeResult::err("getPhoneNumber:fail empty payload")
        }
    }
}

/// Pending user confirmation state for `getPhoneNumber` on a Mini Program session.
#[derive(Debug, Clone)]
pub enum PendingPhoneAuth {
    Ready {
        token: String,
        payload: PhoneAuthPayload,
    },
    NeedsScopeConfirm {
        token: String,
        scope: String,
        is_realtime: bool,
    },
}

impl PendingPhoneAuth {
    pub fn token(&self) -> &str {
        match self {
            Self::Ready { token, .. } | Self::NeedsScopeConfirm { token, .. } => token,
        }
    }
}

/// Loaded Mini Program session ready to serve assets and bridge JS calls.
#[derive(Clone)]
pub struct MiniProgramSession {
    pub session_id: String,
    pub launch: MiniProgramLaunchContext,
    pub metadata: MiniProgramMetadata,
    pub package: MiniProgramPackage,
    pub pending_phone_auth: Option<PendingPhoneAuth>,
}

impl MiniProgramSession {
    /// The native sheet must return the exact outstanding token once.
    /// A stale or missing response must not consume a newer decision.
    pub fn take_phone_auth(&mut self, token: &str) -> Option<PendingPhoneAuth> {
        if token.is_empty() || self.pending_phone_auth.as_ref()?.token() != token {
            return None;
        }
        self.pending_phone_auth.take()
    }

    pub fn virtual_host(&self) -> MiniProgramVirtualHost<'_> {
        MiniProgramVirtualHost {
            package: &self.package,
            launch: &self.launch,
            metadata: Some(&self.metadata),
        }
    }

    pub fn read_asset(&self, path: &str) -> Option<(&'static str, Vec<u8>)> {
        self.virtual_host().read_asset(path)
    }

    /// Build a session purely from local/demo `.wxapkg` bytes (for offline mode, desktop testing, or pre-cached packages).
    pub fn from_local_bytes(
        session_id: String,
        mut launch: MiniProgramLaunchContext,
        raw_wxapkg: &[u8],
    ) -> Result<Self> {
        if launch.app_id.is_empty() {
            launch.app_id = "wx_local_miniprogram".to_string();
        }
        let package = MiniProgramPackage::from_raw_wxapkg(raw_wxapkg, &launch.app_id)?;
        let metadata = MiniProgramMetadata {
            app_id: launch.app_id.clone(),
            username: launch.username.clone().unwrap_or_default(),
            nickname: launch
                .title
                .clone()
                .or_else(|| launch.source_display_name.clone())
                .unwrap_or_else(|| "微信小程序".to_string()),
            icon_url: launch.icon_url.clone().unwrap_or_default(),
            app_version: launch.version.unwrap_or(1),
            ..Default::default()
        };
        Ok(Self {
            session_id,
            launch,
            metadata,
            package,
            pending_phone_auth: None,
        })
    }

    /// Launch a Mini Program over an authenticated WeChat RPC session (without persistent disk cache).
    pub async fn launch_remote(
        session_id: String,
        rpc: &ExtensionRpcSession,
        launch: MiniProgramLaunchContext,
    ) -> Result<Self> {
        let (session, _) = Self::launch_remote_cached(session_id, rpc, launch, None).await?;
        Ok(session)
    }

    /// Launch a Mini Program with official-style cache-first lookup:
    /// 1. If a cached `WxaAttr` + matching `.wxapkg` exist on disk (and `launch.version` does not
    ///    require a newer release), launch immediately from disk without CDN download.
    /// 2. Otherwise run incremental `wxaattrsync` + `launchwxaapp`, check disk cache for the
    ///    resolved `app_version`, and download from CDN only on a disk cache miss.
    ///
    /// Returns `(session, launched_from_cache)` so the caller can trigger a background update check
    /// when `launched_from_cache == true`.
    pub async fn launch_remote_cached(
        session_id: String,
        rpc: &ExtensionRpcSession,
        launch: MiniProgramLaunchContext,
        cache: Option<&MiniProgramDiskCache>,
    ) -> Result<(Self, bool)> {
        Self::launch_remote_cached_with_progress(
            session_id,
            rpc,
            launch,
            cache,
            None,
            std::sync::Arc::new(|| true),
        )
        .await
    }

    pub async fn launch_remote_cached_with_progress(
        session_id: String,
        rpc: &ExtensionRpcSession,
        mut launch: MiniProgramLaunchContext,
        cache: Option<&MiniProgramDiskCache>,
        progress: Option<&LaunchProgressTracker>,
        should_continue: std::sync::Arc<dyn Fn() -> bool + Send + Sync>,
    ) -> Result<(Self, bool)> {
        let set_stage = |stage: &str, msg: &str, frac: Option<f64>, label: Option<&str>| {
            if let Some(p) = progress {
                p.set_stage(stage, msg, frac, label);
            }
        };
        let log_line = |stage: &str, msg: String| {
            if let Some(p) = progress {
                p.log(stage, msg);
            }
        };
        log_line(
            "init",
            format!(
                "app_id={} username={} version={:?} type={} scene={} page={:?}",
                launch.app_id,
                launch.username.as_deref().unwrap_or(""),
                launch.version,
                launch.version_type,
                launch.scene,
                launch.page_path
            ),
        );
        if launch.is_built_in_demo {
            let demo_bytes = demo_pkg::build_demo_wxapkg_bytes()?;
            return Ok((
                Self::from_local_bytes(session_id, launch, &demo_bytes)?,
                false,
            ));
        }
        if let Some(ref b64) = launch.local_wxapkg_base64 {
            let raw = STANDARD.decode(b64)?;
            return Ok((Self::from_local_bytes(session_id, launch, &raw)?, false));
        }

        if launch.app_id.is_empty() && launch.username.is_none() {
            if let Some(ref sl) = launch.short_link.clone() {
                set_stage("short_link", "正在解析小程序短链…", Some(0.05), None);
                if let Ok(resolved) = rpc_check_short_link(rpc, sl, launch.scene, 0).await {
                    if !resolved.app_id.is_empty() {
                        launch.app_id = resolved.app_id;
                    }
                    if launch.page_path.is_none() && !resolved.path.is_empty() {
                        launch.page_path = Some(resolved.path);
                    }
                    if launch.title.is_none() && !resolved.nickname.is_empty() {
                        launch.title = Some(resolved.nickname);
                    }
                    if launch.icon_url.is_none() && !resolved.icon_url.is_empty() {
                        launch.icon_url = Some(resolved.icon_url);
                    }
                    if launch.version.is_none() && resolved.app_version > 0 {
                        launch.version = Some(resolved.app_version);
                    }
                }
            }
        }

        // Repair legacy persisted chat cards where `<weappinfo><type>2</type>` (formal share card type)
        // was misparsed as `version_type = 2` alongside a positive release `version`.
        if launch.version_type == 2
            && launch.version.unwrap_or(0) > 0
            && matches!(
                launch.scene,
                launch::scene::SINGLE_CHAT_CARD
                    | launch::scene::GROUP_CHAT_CARD
                    | launch::scene::GROUP_CARD_WITH_SHARE_TICKET
            )
        {
            launch.version_type = 0;
        }

        let cached_attr = cache.and_then(|c| {
            c.load_attr(
                (!launch.app_id.is_empty()).then_some(launch.app_id.as_str()),
                launch.username.as_deref(),
            )
            .filter(|attr| launch.app_id.is_empty() || attr.metadata.app_id == launch.app_id)
        });

        // Fast path: cache-first launch matching official WeChat's async-update cold start.
        if let (Some(c), Some(ref attr)) = (cache, &cached_attr) {
            let mut meta = attr.metadata.clone();
            let cached_ver = meta.app_version;
            let requested_ver = launch.version.unwrap_or(0);
            if launch.version_type == 0
                && !meta.app_id.is_empty()
                && cached_ver > 0
                && requested_ver <= cached_ver
                && !meta.needs_network_sync()
            {
                let expected_md5 = lookup_main_md5(&meta);
                if let Some(raw) =
                    c.load_package_bytes(&meta.app_id, cached_ver, None, expected_md5.as_deref())
                {
                    set_stage("unpacking", "正在从本地缓存解包小程序…", Some(0.85), Some("主包缓存"));
                    log_line(
                        "cache",
                        format!("hit main package app_id={} v{} bytes={}", meta.app_id, cached_ver, raw.len()),
                    );
                    if let Ok(mut package) = MiniProgramPackage::from_raw_wxapkg(&raw, &meta.app_id)
                    {
                        apply_meta_to_launch(&mut launch, &meta);
                        launch.version = Some(cached_ver);
                        let (target, _) = launch
                            .resolved_route_and_query_for_config(&package.config);
                        let sub_roots = matching_subpackage_roots(&package, &target);
                        for root in sub_roots {
                            if !package.contains_module_code(&root) {
                                set_stage(
                                    "subpackage",
                                    &format!("正在加载分包 {root}…"),
                                    Some(0.9),
                                    Some(&root),
                                );
                                let sub = fetch_subpackage_cached_with_progress(
                                    rpc,
                                    &launch,
                                    &meta,
                                    cached_ver,
                                    &root,
                                    Some(c),
                                    progress,
                                    should_continue.clone(),
                                )
                                .await
                                .map_err(|e| {
                                    log_line("subpackage", format!("failed root={root}: {e:#}"));
                                    e.context(format!("分包加载失败：{root}"))
                                })?;
                                package.merge_subpackage(sub);
                            }
                        }
                        set_stage("plugins", "正在准备运行插件…", Some(0.95), None);
                        game_plugins::mount(
                            rpc, &launch, &mut meta, &mut package, Some(c), cached_ver, &raw, progress,
                        )
                        .await;
                        if meta.open_id.is_none() {
                            if let Ok(lr) = rpc_launch_wxa_app(
                                rpc,
                                &launch.app_id,
                                launch.version_type,
                                cached_ver,
                                launch.scene,
                                launch.page_path.as_deref(),
                            )
                            .await
                            {
                                if lr.action_code == 2 && !lr.alert_msg.is_empty() {
                                    anyhow::bail!(
                                        "{}: {}",
                                        if lr.alert_title.is_empty() {
                                            "无法打开小程序"
                                        } else {
                                            &lr.alert_title
                                        },
                                        lr.alert_msg
                                    );
                                }
                                if !lr.open_id.is_empty() {
                                    meta.open_id = Some(lr.open_id);
                                    let _ = c.save_attr(&meta);
                                }
                            }
                        }
                        set_stage("ready", "解包完成，正在启动页面…", Some(1.0), None);
                        return Ok((
                            Self {
                                session_id,
                                launch,
                                metadata: meta,
                                package,
                                pending_phone_auth: None,
                            },
                            true,
                        ));
                    }
                }
            }
        }

        ensure!(should_continue(), "小程序启动已取消");
        set_stage("sync_attr", "正在同步小程序信息…", Some(0.08), None);
        let mut warnings: Vec<String> = Vec::new();
        let mut meta = match rpc_wxa_attr_sync_incremental(
            rpc,
            launch.username.as_deref(),
            (!launch.app_id.is_empty()).then_some(launch.app_id.as_str()),
            launch.scene,
            cached_attr.as_ref().map(|a| &a.metadata),
        )
        .await
        {
            Ok(m) => {
                log_line(
                    "sync_attr",
                    format!(
                        "ok app_id={} v{} use_module={} modules={} widgets={}",
                        m.app_id,
                        m.app_version,
                        m.use_module,
                        m.modules.len(),
                        m.widgets.len()
                    ),
                );
                if let Some(c) = cache {
                    let _ = c.save_attr(&m);
                }
                m
            }
            Err(e) if !launch.app_id.is_empty() || cached_attr.is_some() => {
                log_line("sync_attr", format!("fallback_cache err={e:#}"));
                warnings.push(format!("[wxaattrsync] {e:#}"));
                cached_attr
                    .as_ref()
                    .map(|a| a.metadata.clone())
                    .unwrap_or_else(|| MiniProgramMetadata {
                        app_id: launch.app_id.clone(),
                        username: launch.username.clone().unwrap_or_default(),
                        ..Default::default()
                    })
            }
            Err(e) => {
                log_line("sync_attr", format!("fatal err={e:#}"));
                return Err(e.context("[wxaattrsync]"));
            }
        };

        apply_meta_to_launch(&mut launch, &meta);
        ensure!(
            !launch.app_id.is_empty(),
            "Unable to resolve Mini Program AppID from wxaattrsync"
        );

        let app_version = if launch.version_type == 0 && meta.app_version > 0 {
            meta.app_version
        } else {
            launch
                .version
                .filter(|&v| v > 0)
                .unwrap_or(meta.app_version)
        };
        ensure!(should_continue(), "小程序启动已取消");
        set_stage("launch_auth", "正在校验启动权限…", Some(0.15), None);
        let launch_res = match rpc_launch_wxa_app(
            rpc,
            &launch.app_id,
            launch.version_type,
            app_version,
            launch.scene,
            launch.page_path.as_deref(),
        )
        .await
        {
            Ok(r) => {
                log_line(
                    "launch_auth",
                    format!("action_code={} open_id_len={}", r.action_code, r.open_id.len()),
                );
                r
            }
            Err(e) => {
                log_line("launch_auth", format!("warn err={e:#}"));
                warnings.push(format!("[launchwxaapp] {e:#}"));
                LaunchActionResult::default()
            }
        };

        if !launch_res.open_id.is_empty() {
            meta.open_id = Some(launch_res.open_id.clone());
            if let Some(c) = cache {
                let _ = c.save_attr(&meta);
            }
        }
        if launch_res.action_code == 2 && !launch_res.alert_msg.is_empty() {
            anyhow::bail!(
                "{}: {}",
                if launch_res.alert_title.is_empty() {
                    "无法打开小程序"
                } else {
                    &launch_res.alert_title
                },
                launch_res.alert_msg
            );
        }

        let expected_md5 = lookup_main_md5(&meta);
        let (raw, resolved_version) = if let Some(raw) = cache.and_then(|c| {
            (launch.version_type == 0)
                .then(|| {
                    c.load_package_bytes(&launch.app_id, app_version, None, expected_md5.as_deref())
                })
                .flatten()
        }) {
            log_line(
                "cache",
                format!("hit remote-synced main v{} bytes={}", app_version, raw.len()),
            );
            (raw, app_version)
        } else {
            set_stage("fetch_url", "正在获取代码包地址…", Some(0.2), Some("主包"));
            let (raw, ver) = fetch_main_package_bytes_with_progress(
                rpc,
                &launch,
                &meta,
                app_version,
                &launch_res,
                &warnings,
                progress,
                should_continue.clone(),
            )
            .await?;
            if launch.version_type == 0 {
                if let Some(c) = cache {
                    let _ = c.save_package_bytes(&launch.app_id, ver, None, &raw);
                }
            }
            (raw, ver)
        };

        ensure!(should_continue(), "小程序启动已取消");
        set_stage("unpacking", "正在校验并解包小程序…", Some(0.92), Some("主包"));
        log_line(
            "unpack",
            format!("unpacking main v{} raw_bytes={}", resolved_version, raw.len()),
        );
        let mut package = MiniProgramPackage::from_raw_wxapkg(&raw, &launch.app_id).map_err(|e| {
            log_line("unpack", format!("failed v{resolved_version}: {e:#}"));
            e.context(format!("[wxapkg_unpack] v{resolved_version}"))
        })?;
        log_line(
            "unpack",
            format!("unpacked files={}", package.files.len()),
        );
        let (target, _) = launch.resolved_route_and_query_for_config(&package.config);
        let sub_roots = matching_subpackage_roots(&package, &target);
        for root in sub_roots {
            if !package.contains_module_code(&root) {
                set_stage(
                    "subpackage",
                    &format!("正在加载分包 {root}…"),
                    Some(0.94),
                    Some(&root),
                );
                let sub = fetch_subpackage_cached_with_progress(
                    rpc,
                    &launch,
                    &meta,
                    resolved_version,
                    &root,
                    cache,
                    progress,
                    should_continue.clone(),
                )
                .await
                .map_err(|e| {
                    log_line("subpackage", format!("failed root={root}: {e:#}"));
                    e.context(format!("分包加载失败：{root}"))
                })?;
                package.merge_subpackage(sub);
            }
        }
        set_stage("plugins", "正在准备运行插件…", Some(0.97), None);
        game_plugins::mount(
            rpc, &launch, &mut meta, &mut package, cache, resolved_version, &raw, progress,
        )
        .await;
        if resolved_version > 0 {
            if meta.app_version == 0 || launch.version_type == 0 {
                meta.app_version = resolved_version;
                if let Some(c) = cache {
                    let _ = c.save_attr(&meta);
                }
            }
            launch.version = Some(resolved_version);
        } else {
            launch.version = Some(meta.app_version);
        }

        set_stage("ready", "解包完成，正在启动页面…", Some(1.0), None);
        Ok((
            Self {
                session_id,
                launch,
                metadata: meta,
                package,
                pending_phone_auth: None,
            },
            false,
        ))
    }

    /// Execute a host bridge method (`login`, `operateWXData`, `request`, `loadSubPackage`).
    pub async fn handle_bridge_invoke(
        &mut self,
        rpc: Option<&ExtensionRpcSession>,
        method: &str,
        params: &Value,
    ) -> BridgeInvokeResult {
        if method == "loadSubPackage" {
            let Some(rpc) = rpc.filter(|_| !self.launch.is_built_in_demo) else {
                return BridgeInvokeResult::ok(json!({ "errMsg": "loadSubPackage:ok" }));
            };
            let root = params
                .get("root")
                .or_else(|| params.get("name"))
                .and_then(|v| v.as_str())
                .unwrap_or_default();
            let pkg_version = self
                .launch
                .version
                .filter(|&v| v > 0)
                .unwrap_or(self.metadata.app_version);
            return match fetch_subpackage(rpc, &self.launch, &self.metadata, pkg_version, root)
                .await
            {
                Ok(sub) => {
                    let mut page_configs = serde_json::to_value(&sub.config.page)
                        .unwrap_or_else(|_| json!({}));
                    if let Some(map) = page_configs.as_object_mut() {
                        runtime::normalize_webview_renderer_in_page_configs(map);
                    }
                    self.package.merge_subpackage(sub);
                    let (view_scripts, service_scripts) =
                        runtime::collect_subpackage_script_groups(&self.package, root);
                    BridgeInvokeResult::ok(json!({
                        "errMsg": "loadSubPackage:ok",
                        "root": root,
                        "viewScripts": view_scripts,
                        "serviceScripts": service_scripts,
                        "pageConfigs": page_configs,
                    }))
                }
                Err(e) => BridgeInvokeResult::err(format!("loadSubPackage:fail {e:#}")),
            };
        }
        invoke_stateless_bridge(&self.launch, &self.metadata, rpc, method, params)
            .await
            .unwrap_or_else(|| {
                BridgeInvokeResult::err(format!("{method}:fail unsupported bridge method"))
            })
    }
}

/// Public wx.authorize accepts one scope. The service context wraps it in
/// an array; host settings and older callers still use a scalar.
fn authorization_scope(params: &Value) -> Option<&str> {
    let value = match params.get("scope")? {
        Value::Array(values) if values.len() == 1 => &values[0],
        other => other,
    };
    let scope = value.as_str()?.trim();
    let suffix = scope.strip_prefix("scope.")?;
    (!suffix.is_empty()
        && suffix.len() <= 100
        && suffix
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || c == b'_'))
    .then_some(scope)
}

/// Execute stateless Mini Program bridge methods (`login`, `operateWXData`, `request`)
/// without holding a lock on the `MiniProgramSession`.
pub async fn invoke_stateless_bridge(
    launch: &MiniProgramLaunchContext,
    metadata: &MiniProgramMetadata,
    rpc: Option<&ExtensionRpcSession>,
    method: &str,
    params: &Value,
) -> Option<BridgeInvokeResult> {
    if launch.local_wxapkg_base64.is_some() && !matches!(method, "verifyPlugin") {
        return Some(BridgeInvokeResult::err(format!(
            "{method}:fail local package offline"
        )));
    }
    if !launch.is_built_in_demo
        && rpc.is_none()
        && matches!(
            method,
            "login"
                | "getSetting"
                | "checkSession"
                | "refreshSession"
                | "authorize"
                | "authorizeConfirm"
                | "getUserInfo"
                | "getUserProfile"
                | "operateWXData"
                | "batchGetContact"
        )
    {
        return Some(BridgeInvokeResult::err(format!(
            "{method}:fail no trusted live session"
        )));
    }
    match method {
        "login" => {
            if let Some(rpc) = rpc.filter(|_| !launch.is_built_in_demo) {
                let scopes: Vec<String> = params
                    .get("scope")
                    .and_then(|v| v.as_array())
                    .map(|arr| {
                        arr.iter()
                            .filter_map(|x| x.as_str().map(str::to_string))
                            .collect()
                    })
                    .unwrap_or_default();
                return Some(
                    match rpc_js_login(
                        rpc,
                        &launch.app_id,
                        &scopes,
                        launch.version_type,
                        launch.scene,
                    )
                    .await
                    {
                        Ok(res) if res.errcode == 0 && !res.code.is_empty() => {
                            BridgeInvokeResult::ok(json!({
                                "code": res.code,
                                "errMsg": "login:ok"
                            }))
                        }
                        Ok(res) => BridgeInvokeResult::err(format!(
                            "login:fail ({}) {}",
                            res.errcode, res.errmsg
                        )),
                        Err(e) => BridgeInvokeResult::err(format!("login:fail {e}")),
                    },
                );
            }
            Some(BridgeInvokeResult::ok(json!({
                "code": format!("demo_code_{}", launch.app_id),
                "errMsg": "login:ok"
            })))
        }
        "operateWXData" => {
            let Some(rpc) = rpc.filter(|_| !launch.is_built_in_demo) else {
                return Some(BridgeInvokeResult::err(
                    "operateWXData:fail offline demo mode",
                ));
            };
            let data_bytes = params
                .get("data")
                .map(|v| {
                    if let Some(s) = v.as_str() {
                        s.as_bytes().to_vec()
                    } else {
                        serde_json::to_vec(v).unwrap_or_default()
                    }
                })
                .unwrap_or_default();
            let scope = params.get("grantScope").and_then(|v| v.as_str());
            Some(
                match rpc_js_operate_wx_data(
                    rpc,
                    &launch.app_id,
                    &data_bytes,
                    scope,
                    launch.version_type,
                    launch.scene,
                )
                .await
                {
                    Ok(res) if res.errcode == 0 => BridgeInvokeResult::ok(json!({
                        "data": res.data_utf8,
                        "errMsg": "operateWXData:ok"
                    })),
                    Ok(res) => BridgeInvokeResult::err(format!(
                        "operateWXData:fail ({}) {}",
                        res.errcode, res.errmsg
                    )),
                    Err(e) => BridgeInvokeResult::err(format!("operateWXData:fail {e}")),
                },
            )
        }
        "getSetting" => {
            if let Some(rpc) = rpc.filter(|_| !launch.is_built_in_demo) {
                return Some(
                    match rpc_wxa_get_auth_info(rpc, &launch.app_id, launch.username.as_deref())
                        .await
                    {
                        Ok(res) if res.errcode == 0 => {
                            let mut auth_setting = serde_json::Map::new();
                            for item in res.items {
                                if !item.scope.is_empty() && matches!(item.state, 1 | 2) {
                                    auth_setting.insert(item.scope, Value::Bool(item.state == 1));
                                }
                            }
                            let mut body = serde_json::Map::new();
                            body.insert("authSetting".to_string(), Value::Object(auth_setting));
                            body.insert("errMsg".to_string(), json!("getSetting:ok"));
                            BridgeInvokeResult::ok(Value::Object(body))
                        }
                        Ok(res) => BridgeInvokeResult::err(format!(
                            "getSetting:fail ({}) {}",
                            res.errcode, res.errmsg
                        )),
                        Err(e) => BridgeInvokeResult::err(format!("getSetting:fail {e}")),
                    },
                );
            }
            let mut body = serde_json::Map::new();
            body.insert("authSetting".to_string(), json!({ "scope.userInfo": true }));
            body.insert(
                "subscriptionsSetting".to_string(),
                json!({ "mainSwitch": true, "itemSettings": {} }),
            );
            body.insert("errMsg".to_string(), json!("getSetting:ok"));
            Some(BridgeInvokeResult::ok(Value::Object(body)))
        }
        "checkSession" | "refreshSession" => {
            if let Some(rpc) = rpc.filter(|_| !launch.is_built_in_demo) {
                return Some(
                    match rpc_js_refresh_session(
                        rpc,
                        &launch.app_id,
                        launch.version_type,
                        launch.scene,
                    )
                    .await
                    {
                        Ok(res) if res.errcode == 0 => {
                            let expire_in = if res.session_expire_in == 0 {
                                7200
                            } else {
                                res.session_expire_in
                            };
                            BridgeInvokeResult::ok(json!({
                                "expireIn": expire_in,
                                "errMsg": format!("{method}:ok")
                            }))
                        }
                        Ok(res) => BridgeInvokeResult::err(format!(
                            "{method}:fail ({}) {}",
                            res.errcode, res.errmsg
                        )),
                        Err(e) => BridgeInvokeResult::err(format!("{method}:fail {e}")),
                    },
                );
            }
            Some(BridgeInvokeResult::ok(json!({
                "expireIn": 7200,
                "errMsg": format!("{method}:ok")
            })))
        }
        "authorize" => {
            let scope = authorization_scope(params).unwrap_or_default().to_owned();
            if scope.is_empty() {
                return Some(BridgeInvokeResult::err("authorize:fail invalid scope"));
            }
            if let Some(rpc) = rpc.filter(|_| !launch.is_built_in_demo) {
                let scopes = vec![scope.clone()];
                return Some(
                    match rpc_js_authorize(
                        rpc,
                        &launch.app_id,
                        &scopes,
                        launch.version_type,
                        launch.scene,
                    )
                    .await
                    {
                        Ok(res) if res.errcode == 0 => BridgeInvokeResult::ok(json!({
                            "errMsg": "authorize:ok"
                        })),
                        Ok(res) if res.errcode == -12000 => {
                            let scope_desc = res
                                .scopes
                                .first()
                                .map(|s| s.scope_desc.clone())
                                .filter(|d| !d.is_empty())
                                .unwrap_or_else(|| scope.clone());
                            BridgeInvokeResult::ok(json!({
                                "needsConfirm": true,
                                "scope": scope,
                                "scopeDesc": scope_desc,
                                "appName": res.app_name,
                                "appIconUrl": res.app_icon_url,
                                "errMsg": "authorize:confirm"
                            }))
                        }
                        Ok(res) => BridgeInvokeResult::err(format!(
                            "authorize:fail ({}) {}",
                            res.errcode, res.errmsg
                        )),
                        Err(e) => BridgeInvokeResult::err(format!("authorize:fail {e}")),
                    },
                );
            }
            Some(BridgeInvokeResult::ok(json!({
                "errMsg": "authorize:ok"
            })))
        }
        "getUserInfo" | "getUserProfile" => {
            let lang = params
                .get("lang")
                .and_then(|v| v.as_str())
                .filter(|s| !s.is_empty())
                .unwrap_or("zh_CN");
            let fallback_user_info = json!({
                "nickName": launch.account_display_name.as_deref().filter(|s| !s.is_empty()).unwrap_or("微信用户"),
                "avatarUrl": "",
                "gender": 0,
                "country": "",
                "province": "",
                "city": "",
                "language": lang
            });
            let fallback_raw =
                serde_json::to_string(&fallback_user_info).unwrap_or_else(|_| "{}".to_string());
            if let Some(rpc) = rpc.filter(|_| !launch.is_built_in_demo) {
                let payload = json!({
                    "api_name": "webapi_getuserinfo",
                    "data": { "lang": lang },
                    "with_credentials": true
                });
                let payload_bytes = serde_json::to_vec(&payload).unwrap_or_default();
                // Only native consent can confirm a scope. Do not silently turn
                // -12000 into a grant or a real API error into a demo profile.
                let response = rpc_js_operate_wx_data(
                    rpc,
                    &launch.app_id,
                    &payload_bytes,
                    None,
                    launch.version_type,
                    launch.scene,
                )
                .await;
                return Some(match response {
                    Ok(result) if result.errcode == 0 => {
                        live_user_profile(method, &result.data_utf8)
                    }
                    Ok(result) => {
                        BridgeInvokeResult::err(format!("{method}:fail ({})", result.errcode))
                    }
                    Err(_) => BridgeInvokeResult::err(format!("{method}:fail request failed")),
                });
            }
            Some(BridgeInvokeResult::ok(json!({
                "userInfo": fallback_user_info,
                "rawData": fallback_raw,
                "signature": "",
                "encryptedData": "",
                "iv": "",
                "errMsg": format!("{method}:ok")
            })))
        }
        "verifyPlugin" => {
            let plugins = params
                .get("data")
                .and_then(|d| d.get("plugins"))
                .or_else(|| params.get("plugins"))
                .and_then(|v| v.as_array())
                .cloned()
                .unwrap_or_default();
            if plugins.is_empty() || plugins.len() > 64 {
                return Some(BridgeInvokeResult::err(
                    "verifyPlugin:fail invalid plugin list",
                ));
            }
            let mut verified = Vec::with_capacity(plugins.len());
            for item in &plugins {
                let provider = item
                    .get("provider")
                    .or_else(|| item.get("appid"))
                    .and_then(|v| v.as_str())
                    .unwrap_or("");
                let ver = match item.get("inner_version").or_else(|| item.get("version")) {
                    Some(raw) => raw
                        .as_u64()
                        .or_else(|| raw.as_str().and_then(|v| v.parse::<u64>().ok()))
                        .filter(|v| *v > 0 && *v <= u64::from(u32::MAX)),
                    None => Some(0),
                };
                let Some(declared) = metadata.plugins.iter().find(|p| {
                    !provider.is_empty()
                        && p.provider == provider
                        && p.inner_version > 0
                        && (ver == Some(0) || ver == Some(u64::from(p.inner_version)))
                }) else {
                    return Some(BridgeInvokeResult::err(
                        "verifyPlugin:fail unknown plugin or version",
                    ));
                };
                verified.push(json!({
                    "provider": provider,
                    "inner_version": declared.inner_version,
                    "status": 1,
                    "errcode": 0
                }));
            }
            Some(BridgeInvokeResult::ok(json!({
                "errMsg": "verifyPlugin:ok",
                "data": { "plugins": verified }
            })))
        }
        "batchGetContact" => {
            let app_ids: Vec<String> = params
                .get("appIds")
                .or_else(|| params.get("appidList"))
                .and_then(|v| v.as_array())
                .map(|arr| {
                    arr.iter()
                        .filter_map(|x| {
                            x.as_str()
                                .map(str::trim)
                                .filter(|s| !s.is_empty())
                                .map(str::to_string)
                        })
                        .collect()
                })
                .unwrap_or_default();
            if app_ids.is_empty() {
                return Some(BridgeInvokeResult::ok(json!({
                    "errMsg": "batchGetContact:ok",
                    "contactList": []
                })));
            }
            if let Some(rpc) = rpc.filter(|_| !launch.is_built_in_demo) {
                let req_items: Vec<BatchWxaAttrSyncReqItem> = app_ids
                    .iter()
                    .map(|aid| BatchWxaAttrSyncReqItem {
                        username: None,
                        app_id: Some(aid.clone()),
                        last_attr_version: None,
                    })
                    .collect();
                if let Ok(list) = rpc_batch_wxa_attr_sync(rpc, &req_items).await {
                    let contacts: Vec<Value> = list
                        .into_iter()
                        .map(|m| {
                            json!({
                                "appId": m.app_id,
                                "username": m.username,
                                "nickName": m.nickname,
                                "iconUrl": m.icon_url,
                                "signature": m.signature,
                                "appVersion": m.app_version,
                            })
                        })
                        .collect();
                    return Some(BridgeInvokeResult::ok(json!({
                        "errMsg": "batchGetContact:ok",
                        "contactList": contacts
                    })));
                }
            }
            if !launch.is_built_in_demo {
                return Some(BridgeInvokeResult::err(
                    "batchGetContact:fail lookup failed",
                ));
            }
            let fallback: Vec<Value> = app_ids
                .into_iter()
                .map(|aid| {
                    json!({
                        "appId": aid,
                        "username": "",
                        "nickName": "",
                        "iconUrl": "",
                        "signature": "",
                        "appVersion": 0
                    })
                })
                .collect();
            Some(BridgeInvokeResult::ok(json!({
                "errMsg": "batchGetContact:ok",
                "contactList": fallback
            })))
        }
        "authorizeConfirm" => {
            let scope = authorization_scope(params).unwrap_or_default().to_owned();
            let allow = match params.get("allow").and_then(Value::as_bool) {
                Some(decision) => decision,
                None => return Some(BridgeInvokeResult::err("authorize:fail missing decision")),
            };
            if scope.is_empty() {
                return Some(BridgeInvokeResult::err("authorize:fail invalid scope"));
            }
            let Some(rpc) = rpc.filter(|_| !launch.is_built_in_demo) else {
                return Some(if allow {
                    BridgeInvokeResult::ok(json!({ "errMsg": "authorize:ok" }))
                } else {
                    BridgeInvokeResult::err("authorize:fail auth deny")
                });
            };
            let scopes = vec![scope];
            Some(
                match rpc_js_authorize_confirm(
                    rpc,
                    &launch.app_id,
                    &scopes,
                    allow,
                    launch.version_type,
                    launch.scene,
                )
                .await
                {
                    Ok((0, _)) if allow => {
                        BridgeInvokeResult::ok(json!({ "errMsg": "authorize:ok" }))
                    }
                    Ok((0, _)) => BridgeInvokeResult::err("authorize:fail auth deny"),
                    Ok((code, msg)) => {
                        BridgeInvokeResult::err(format!("authorize:fail ({code}) {msg}"))
                    }
                    Err(e) => BridgeInvokeResult::err(format!("authorize:fail {e}")),
                },
            )
        }
        "request" => Some(proxy_http_request(launch, metadata, params).await),
        "downloadFile" => Some(proxy_download_file(launch, metadata, params).await),
        "uploadFile" => Some(proxy_upload_file(launch, metadata, params).await),
        "openBusinessView" => {
            let Some(rpc) = rpc.filter(|_| !launch.is_built_in_demo) else {
                return Some(BridgeInvokeResult::err(
                    "openBusinessView:fail no trusted live session",
                ));
            };
            let business_type = params
                .get("businessType")
                .and_then(|v| v.as_str())
                .map(str::trim)
                .unwrap_or("");
            if business_type.is_empty() {
                return Some(BridgeInvokeResult::err(
                    "openBusinessView:fail invalid businessType",
                ));
            }
            let mut query = params
                .get("queryString")
                .or_else(|| params.get("query"))
                .and_then(|v| v.as_str())
                .map(str::trim)
                .unwrap_or("")
                .to_owned();
            if query.is_empty() {
                if let Some(extra) = params.get("extraData").and_then(|v| v.as_object()) {
                    let mut ser = url::form_urlencoded::Serializer::new(String::new());
                    for (k, v) in extra {
                        let vs = match v {
                            Value::String(s) => s.clone(),
                            Value::Null => continue,
                            other => other.to_string(),
                        };
                        ser.append_pair(k, &vs);
                    }
                    query = ser.finish();
                }
            }
            Some(
                match rpc_launch_business_wxaapp(rpc, business_type, &query, &launch.app_id, "").await
                {
                    Ok(res) if res.errcode == 0 => BridgeInvokeResult::ok(json!({
                        "errMsg": "openBusinessView:ok",
                        "appId": res.app_id,
                        "path": res.path,
                        "pathAndQuery": res.path_and_query,
                        "liteAppId": res.lite_app_id,
                        "liteAppPage": res.lite_app_page,
                        "liteAppQuery": res.lite_app_query,
                    })),
                    Ok(res) => BridgeInvokeResult::err(format!(
                        "openBusinessView:fail ({}) {}",
                        res.errcode, res.errmsg
                    )),
                    Err(e) => BridgeInvokeResult::err(format!("openBusinessView:fail {e:#}")),
                },
            )
        }
        "requestPaymentPrepare" => Some(prepare_wxaruntime_payment(launch, rpc, params).await),
        "requestPaymentPoll" => Some(poll_wxaruntime_payment(params).await),
        _ => None,
    }
}

fn live_user_profile(method: &str, raw: &str) -> BridgeInvokeResult {
    let fail = || BridgeInvokeResult::err(format!("{method}:fail invalid user information"));
    let Ok(envelope) = serde_json::from_str::<Value>(raw) else {
        return fail();
    };
    let nested = envelope.get("data").and_then(|data| {
        if data.is_object() {
            Some(data.clone())
        } else {
            serde_json::from_str::<Value>(data.as_str()?).ok()
        }
    });
    let body = nested
        .as_ref()
        .filter(|data| data.get("userInfo").is_some() || data.get("rawData").is_some())
        .unwrap_or(&envelope);
    for layer in [&envelope, body] {
        for key in ["err_code", "errcode", "errCode", "ret"] {
            if layer.get(key).is_some_and(|code| code.as_i64() != Some(0)) {
                return fail();
            }
        }
    }
    let raw = body
        .get("rawData")
        .or_else(|| body.get("data"))
        .and_then(Value::as_str);
    let Some(user) = body
        .get("userInfo")
        .cloned()
        .or_else(|| raw.and_then(|s| serde_json::from_str(s).ok()))
        .or_else(|| {
            nested
                .as_ref()
                .filter(|v| v.get("nickName").is_some())
                .cloned()
        })
    else {
        return fail();
    };
    if !user.is_object()
        || !["nickName", "avatarUrl"].iter().any(|key| {
            user.get(*key)
                .and_then(Value::as_str)
                .is_some_and(|v| !v.is_empty())
        })
    {
        return fail();
    }
    let mut result = json!({
        "errMsg": format!("{method}:ok"),
        "rawData": raw.map(str::to_string).unwrap_or_else(|| user.to_string()),
        "userInfo": user
    });
    for key in ["signature", "encryptedData", "iv", "cloudID"] {
        if let Some(value) = body.get(key).and_then(Value::as_str) {
            result[key] = json!(value);
        }
    }
    BridgeInvokeResult::ok(result)
}

pub(crate) fn value_to_param_string(v: &Value) -> Option<String> {
    match v {
        Value::Null => None,
        Value::String(s) => Some(s.clone()),
        Value::Bool(b) => Some(b.to_string()),
        Value::Number(n) => Some(n.to_string()),
        Value::Array(_) | Value::Object(_) => serde_json::to_string(v).ok(),
    }
}

/// Prepare URL query parameters and optional request body for `wx.request`.
/// Returns `(body_bytes, needs_default_json_content_type)`.
pub(crate) fn prepare_http_request_parts(
    parsed: &mut url::Url,
    method: &str,
    headers: Option<&serde_json::Map<String, Value>>,
    data: Option<&Value>,
) -> (Option<Vec<u8>>, bool) {
    let mut has_content_type = false;
    let mut is_form_urlencoded = false;
    if let Some(hdrs) = headers {
        for (k, v) in hdrs {
            if k.eq_ignore_ascii_case("content-type") {
                has_content_type = true;
                if let Some(vs) = v.as_str() {
                    if vs
                        .to_ascii_lowercase()
                        .contains("application/x-www-form-urlencoded")
                    {
                        is_form_urlencoded = true;
                    }
                }
            }
        }
    }

    let is_bodyless_method = matches!(method, "GET" | "HEAD" | "DELETE");
    if is_bodyless_method {
        if let Some(Value::Object(map)) = data {
            let mut qp = parsed.query_pairs_mut();
            for (k, v) in map {
                if let Some(sv) = value_to_param_string(v) {
                    qp.append_pair(k, &sv);
                }
            }
        }
        return (None, false);
    }

    match data {
        None | Some(Value::Null) => (None, false),
        Some(Value::Object(map)) if is_form_urlencoded => {
            let mut ser = url::form_urlencoded::Serializer::new(String::new());
            for (k, v) in map {
                if let Some(sv) = value_to_param_string(v) {
                    ser.append_pair(k, &sv);
                }
            }
            (Some(ser.finish().into_bytes()), false)
        }
        Some(Value::String(s)) => (Some(s.as_bytes().to_vec()), !has_content_type),
        Some(other) => (
            Some(serde_json::to_vec(other).unwrap_or_default()),
            !has_content_type,
        ),
    }
}

const MAX_COOKIE_BUCKETS: usize = 256;
const MAX_COOKIES_PER_BUCKET: usize = 64;
const MAX_COOKIE_ENTRY_BYTES: usize = 4096;

#[derive(Default)]
struct CookieBucket {
    cookies: std::collections::BTreeMap<String, String>,
    last_used_tick: u64,
}

#[derive(Default)]
struct BoundedCookieJar {
    tick: u64,
    buckets: std::collections::HashMap<(String, String), CookieBucket>,
}

impl BoundedCookieJar {
    fn next_tick(&mut self) -> u64 {
        self.tick = self.tick.wrapping_add(1);
        self.tick
    }

    fn evict_lru_bucket_if_needed(&mut self) {
        while self.buckets.len() >= MAX_COOKIE_BUCKETS {
            let Some(oldest_key) = self
                .buckets
                .iter()
                .min_by_key(|(_, b)| b.last_used_tick)
                .map(|(k, _)| k.clone())
            else {
                break;
            };
            self.buckets.remove(&oldest_key);
        }
    }
}

static APP_COOKIE_JAR: std::sync::LazyLock<std::sync::Mutex<BoundedCookieJar>> =
    std::sync::LazyLock::new(|| std::sync::Mutex::new(BoundedCookieJar::default()));

fn normalize_cookie_domain(raw: &str) -> String {
    raw.trim().trim_start_matches('.').to_ascii_lowercase()
}

fn cookie_domain_matches(host: &str, domain: &str) -> bool {
    if domain.is_empty() {
        return true;
    }
    host == domain
        || (host.len() > domain.len()
            && host.ends_with(domain)
            && host.as_bytes()[host.len() - domain.len() - 1] == b'.')
}

fn store_session_cookies(app_id: &str, request_host: &str, set_cookies: &[String]) {
    if app_id.is_empty() || set_cookies.is_empty() {
        return;
    }
    let Ok(mut jar) = APP_COOKIE_JAR.lock() else {
        return;
    };
    let default_domain = normalize_cookie_domain(request_host);
    for raw in set_cookies {
        let mut parts = raw.split(';');
        let nv = parts.next().unwrap_or("").trim();
        let Some((name, val)) = nv.split_once('=') else {
            continue;
        };
        let k = name.trim();
        let v = val.trim();
        if k.is_empty() {
            continue;
        }
        let mut domain = default_domain.clone();
        let mut domain_mismatch = false;
        let mut delete = false;
        for attr in parts {
            let attr = attr.trim();
            if let Some((ak, av)) = attr.split_once('=') {
                let ak_lc = ak.trim().to_ascii_lowercase();
                let av = av.trim();
                if ak_lc == "domain" && !av.is_empty() {
                    let cand = normalize_cookie_domain(av);
                    if default_domain.is_empty() || cookie_domain_matches(&default_domain, &cand) {
                        domain = cand;
                    } else {
                        domain_mismatch = true;
                        break;
                    }
                } else if ak_lc == "max-age" {
                    if let Ok(secs) = av.parse::<i64>() {
                        if secs <= 0 {
                            delete = true;
                        }
                    }
                }
            }
        }
        if domain_mismatch {
            continue;
        }
        let bucket_key = (app_id.to_string(), domain);
        if delete {
            let tick = jar.next_tick();
            let mut should_remove_bucket = false;
            if let Some(bucket) = jar.buckets.get_mut(&bucket_key) {
                bucket.cookies.remove(k);
                bucket.last_used_tick = tick;
                should_remove_bucket = bucket.cookies.is_empty();
            }
            if should_remove_bucket {
                jar.buckets.remove(&bucket_key);
            }
            continue;
        }
        if k.len().saturating_add(v.len()) > MAX_COOKIE_ENTRY_BYTES {
            continue;
        }
        if !jar.buckets.contains_key(&bucket_key) {
            jar.evict_lru_bucket_if_needed();
        }
        let tick = jar.next_tick();
        let bucket = jar.buckets.entry(bucket_key).or_default();
        bucket.last_used_tick = tick;
        if !bucket.cookies.contains_key(k) && bucket.cookies.len() >= MAX_COOKIES_PER_BUCKET {
            if let Some(evict_cookie) = bucket.cookies.keys().next().cloned() {
                bucket.cookies.remove(&evict_cookie);
            }
        }
        bucket.cookies.insert(k.to_string(), v.to_string());
    }
}

fn session_cookie_header(app_id: &str, request_host: &str) -> Option<String> {
    if app_id.is_empty() {
        return None;
    }
    let mut jar = APP_COOKIE_JAR.lock().ok()?;
    let tick = jar.next_tick();
    let host_lc = normalize_cookie_domain(request_host);
    let mut merged = std::collections::BTreeMap::new();
    for ((entry_app, entry_domain), bucket) in jar.buckets.iter_mut() {
        if entry_app != app_id {
            continue;
        }
        if host_lc.is_empty() || cookie_domain_matches(&host_lc, entry_domain) {
            bucket.last_used_tick = tick;
            for (k, v) in &bucket.cookies {
                merged.insert(k.clone(), v.clone());
            }
        }
    }
    if merged.is_empty() {
        return None;
    }
    Some(
        merged
            .into_iter()
            .map(|(k, v)| format!("{k}={v}"))
            .collect::<Vec<_>>()
            .join("; "),
    )
}

fn permits_network_url(target: &url::Url, domains: &[String]) -> bool {
    if target.scheme() != "https"
        || target.host_str().is_none()
        || !target.username().is_empty()
        || target.password().is_some()
    {
        return false;
    }
    domains.iter().any(|raw| {
        let origin = if raw.contains("://") {
            raw.clone()
        } else {
            format!("https://{raw}")
        };
        url::Url::parse(&origin).is_ok_and(|allowed| {
            allowed.scheme() == "https"
                && allowed.username().is_empty()
                && allowed.password().is_none()
                && allowed.host_str() == target.host_str()
                && allowed.port_or_known_default() == target.port_or_known_default()
                && allowed.path() == "/"
                && allowed.fragment().is_none()
                && allowed.query().is_none()
        })
    })
}

fn app_redirects(origin: url::Origin) -> reqwest::redirect::Policy {
    reqwest::redirect::Policy::custom(move |attempt| {
        let next = attempt.url();
        if attempt.previous().len() >= 8
            || next.origin() != origin
            || !next.username().is_empty()
            || next.password().is_some()
        {
            attempt.error("invalid app redirect")
        } else {
            attempt.follow()
        }
    })
}

fn valid_app_header(name: &str) -> bool {
    !matches!(
        name.trim().to_ascii_lowercase().as_str(),
        "referer"
            | "host"
            | "content-length"
            | "transfer-encoding"
            | "connection"
            | "upgrade"
            | "proxy-authorization"
            | "proxy-connection"
            | "te"
            | "trailer"
    )
}

async fn proxy_http_request(
    launch: &MiniProgramLaunchContext,
    metadata: &MiniProgramMetadata,
    params: &Value,
) -> BridgeInvokeResult {
    let Some(raw_url) = params.get("url").and_then(|v| v.as_str()) else {
        return BridgeInvokeResult::err("request:fail invalid url");
    };
    let Ok(mut parsed) = url::Url::parse(raw_url) else {
        return BridgeInvokeResult::err("request:fail invalid url");
    };
    if !permits_network_url(&parsed, &metadata.request_domains) {
        return BridgeInvokeResult::err("request:fail url not in domain list");
    }
    let request_host = parsed.host_str().unwrap_or("").to_string();
    let method_str = params
        .get("method")
        .and_then(|v| v.as_str())
        .unwrap_or("GET")
        .to_ascii_uppercase();
    let Ok(method) = reqwest::Method::from_bytes(method_str.as_bytes()) else {
        return BridgeInvokeResult::err("request:fail invalid method");
    };
    let timeout_ms = params
        .get("timeout")
        .and_then(|v| v.as_u64())
        .unwrap_or(15_000)
        .clamp(500, 60_000);

    let referer = format!(
        "https://servicewechat.com/{}/{}/page-frame.html",
        launch.app_id, metadata.app_version
    );
    let manual_redirect = params
        .get("redirect")
        .and_then(|v| v.as_str())
        .is_some_and(|r| r.eq_ignore_ascii_case("manual"));
    let mut client_builder = reqwest::Client::builder()
        .redirect(app_redirects(parsed.origin()))
        .timeout(std::time::Duration::from_millis(timeout_ms));
    if manual_redirect {
        client_builder = client_builder.redirect(reqwest::redirect::Policy::none());
    }
    let Ok(client) = client_builder.build() else {
        return BridgeInvokeResult::err("request:fail client init");
    };

    let headers_map = params.get("header").and_then(|v| v.as_object());
    let (body_bytes, needs_default_json_ct) =
        prepare_http_request_parts(&mut parsed, &method_str, headers_map, params.get("data"));

    let mut has_user_agent = false;
    let mut has_cookie = false;
    let mut req = client.request(method, parsed).header("Referer", referer);
    if let Some(headers) = headers_map {
        for (k, v) in headers {
            if !valid_app_header(k) {
                continue;
            }
            if k.eq_ignore_ascii_case("user-agent") {
                has_user_agent = true;
            }
            if k.eq_ignore_ascii_case("cookie") {
                has_cookie = true;
            }
            if let Some(vs) = value_to_param_string(v) {
                req = req.header(k, vs);
            }
        }
    }
    if !has_cookie {
        if let Some(cookie_hdr) = session_cookie_header(&launch.app_id, &request_host) {
            req = req.header("Cookie", cookie_hdr);
        }
    }
    if !has_user_agent {
        req = req.header(
            "User-Agent",
            "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Mobile/15E148 MicroMessenger/8.0.81(0x18005130) NetType/WIFI Language/zh_CN",
        );
    }
    if needs_default_json_ct {
        req = req.header("Content-Type", "application/json");
    }
    if let Some(body) = body_bytes {
        req = req.body(body);
    }

    match req.send().await {
        Ok(resp) => {
            let status = resp.status().as_u16();
            let mut hdr_map = serde_json::Map::new();
            for (k, v) in resp.headers() {
                if let Ok(vs) = v.to_str() {
                    hdr_map.insert(k.as_str().to_string(), Value::String(vs.to_string()));
                }
            }
            let cookies: Vec<String> = resp
                .headers()
                .get_all(reqwest::header::SET_COOKIE)
                .iter()
                .filter_map(|v| v.to_str().ok().map(str::to_string))
                .collect();
            store_session_cookies(&launch.app_id, &request_host, &cookies);
            let bytes = match read_response_bytes_bounded(resp, MAX_TRANSFER_BYTES).await {
                Ok(b) => b,
                Err(BoundedReadError::TooLarge) => {
                    return BridgeInvokeResult::err("request:fail exceed max response size")
                }
                Err(BoundedReadError::Transport(e)) => {
                    return BridgeInvokeResult::err(format!("request:fail body {e}"))
                }
            };
            let response_type = params
                .get("responseType")
                .and_then(|v| v.as_str())
                .unwrap_or("text");
            if response_type.eq_ignore_ascii_case("arraybuffer") {
                return BridgeInvokeResult::ok(json!({
                    "dataBase64": STANDARD.encode(&bytes),
                    "isArrayBuffer": true,
                    "statusCode": status,
                    "header": hdr_map,
                    "cookies": cookies,
                    "errMsg": "request:ok"
                }));
            }
            let data_type = params
                .get("dataType")
                .and_then(|v| v.as_str())
                .unwrap_or("json");
            let text = String::from_utf8_lossy(&bytes).into_owned();
            let data_val = if data_type.eq_ignore_ascii_case("json") {
                serde_json::from_str::<Value>(&text).unwrap_or(Value::String(text))
            } else {
                Value::String(text)
            };
            BridgeInvokeResult::ok(json!({
                "data": data_val,
                "statusCode": status,
                "header": hdr_map,
                "cookies": cookies,
                "errMsg": "request:ok"
            }))
        }
        Err(e) => BridgeInvokeResult::err(format!("request:fail {e}")),
    }
}

const MAX_TRANSFER_BYTES: usize = 20 * 1024 * 1024;

#[derive(Debug)]
enum BoundedReadError {
    TooLarge,
    Transport(reqwest::Error),
}

async fn read_response_bytes_bounded(
    mut resp: reqwest::Response,
    max_bytes: usize,
) -> Result<Vec<u8>, BoundedReadError> {
    if resp.content_length().is_some_and(|l| l > max_bytes as u64) {
        return Err(BoundedReadError::TooLarge);
    }
    let cap = resp
        .content_length()
        .map(|l| (l as usize).min(max_bytes))
        .unwrap_or(0)
        .min(256 * 1024);
    let mut out = Vec::with_capacity(cap);
    while let Some(chunk) = resp.chunk().await.map_err(BoundedReadError::Transport)? {
        if out.len().saturating_add(chunk.len()) > max_bytes {
            return Err(BoundedReadError::TooLarge);
        }
        out.extend_from_slice(&chunk);
    }
    Ok(out)
}

async fn proxy_download_file(
    launch: &MiniProgramLaunchContext,
    metadata: &MiniProgramMetadata,
    params: &Value,
) -> BridgeInvokeResult {
    let Some(raw_url) = params.get("url").and_then(|v| v.as_str()) else {
        return BridgeInvokeResult::err("downloadFile:fail invalid url");
    };
    let Ok(parsed) = url::Url::parse(raw_url) else {
        return BridgeInvokeResult::err("downloadFile:fail invalid url");
    };
    if !permits_network_url(&parsed, &metadata.download_domains) {
        return BridgeInvokeResult::err("downloadFile:fail url not in domain list");
    }
    let timeout_ms = params
        .get("timeout")
        .and_then(|v| v.as_u64())
        .unwrap_or(30_000)
        .clamp(500, 120_000);
    let referer = format!(
        "https://servicewechat.com/{}/{}/page-frame.html",
        launch.app_id, metadata.app_version
    );
    let Ok(client) = reqwest::Client::builder()
        .redirect(app_redirects(parsed.origin()))
        .timeout(std::time::Duration::from_millis(timeout_ms))
        .build()
    else {
        return BridgeInvokeResult::err("downloadFile:fail client init");
    };
    let mut req = client.get(parsed).header("Referer", referer).header(
        "User-Agent",
        "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Mobile/15E148 MicroMessenger/8.0.81(0x18005130) NetType/WIFI Language/zh_CN",
    );
    if let Some(headers) = params.get("header").and_then(|v| v.as_object()) {
        for (k, v) in headers {
            if !valid_app_header(k) {
                continue;
            }
            if let Some(vs) = value_to_param_string(v) {
                req = req.header(k, vs);
            }
        }
    }
    match req.send().await {
        Ok(resp) => {
            let status = resp.status().as_u16();
            let content_type = resp
                .headers()
                .get(reqwest::header::CONTENT_TYPE)
                .and_then(|v| v.to_str().ok())
                .unwrap_or("application/octet-stream")
                .to_string();
            let mut hdr_map = serde_json::Map::new();
            for (k, v) in resp.headers() {
                if let Ok(vs) = v.to_str() {
                    hdr_map.insert(k.as_str().to_string(), Value::String(vs.to_string()));
                }
            }
            let bytes = match read_response_bytes_bounded(resp, MAX_TRANSFER_BYTES).await {
                Ok(b) => b,
                Err(BoundedReadError::TooLarge) => {
                    return BridgeInvokeResult::err("downloadFile:fail exceed max file size")
                }
                Err(BoundedReadError::Transport(e)) => {
                    return BridgeInvokeResult::err(format!("downloadFile:fail {e}"))
                }
            };
            BridgeInvokeResult::ok(json!({
                "statusCode": status,
                "dataBase64": STANDARD.encode(&bytes),
                "contentType": content_type,
                "header": hdr_map,
                "errMsg": "downloadFile:ok"
            }))
        }
        Err(e) => BridgeInvokeResult::err(format!("downloadFile:fail {e}")),
    }
}

async fn proxy_upload_file(
    launch: &MiniProgramLaunchContext,
    metadata: &MiniProgramMetadata,
    params: &Value,
) -> BridgeInvokeResult {
    let Some(raw_url) = params.get("url").and_then(|v| v.as_str()) else {
        return BridgeInvokeResult::err("uploadFile:fail invalid url");
    };
    let Ok(parsed) = url::Url::parse(raw_url) else {
        return BridgeInvokeResult::err("uploadFile:fail invalid url");
    };
    if !permits_network_url(&parsed, &metadata.upload_domains) {
        return BridgeInvokeResult::err("uploadFile:fail url not in domain list");
    }
    let field_name = params
        .get("name")
        .and_then(|v| v.as_str())
        .filter(|s| !s.is_empty())
        .unwrap_or("file");
    let file_name = params
        .get("fileName")
        .and_then(|v| v.as_str())
        .filter(|s| !s.is_empty())
        .unwrap_or("upload.bin");
    let file_b64 = params
        .get("fileBase64")
        .and_then(|v| v.as_str())
        .unwrap_or("");
    let Ok(file_bytes) = STANDARD.decode(file_b64) else {
        return BridgeInvokeResult::err("uploadFile:fail invalid file data");
    };
    if file_bytes.len() > MAX_TRANSFER_BYTES {
        return BridgeInvokeResult::err("uploadFile:fail exceed max file size");
    }
    let timeout_ms = params
        .get("timeout")
        .and_then(|v| v.as_u64())
        .unwrap_or(30_000)
        .clamp(500, 120_000);
    let boundary = format!(
        "----wxFormBoundary{:x}",
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(1)
    );
    let mut body = Vec::new();
    if let Some(form_data) = params.get("formData").and_then(|v| v.as_object()) {
        for (k, v) in form_data {
            if let Some(vs) = value_to_param_string(v) {
                let safe_k = k.replace('"', "_");
                body.extend_from_slice(format!("--{boundary}\r\n").as_bytes());
                body.extend_from_slice(
                    format!("Content-Disposition: form-data; name=\"{safe_k}\"\r\n\r\n").as_bytes(),
                );
                body.extend_from_slice(vs.as_bytes());
                body.extend_from_slice(b"\r\n");
            }
        }
    }
    let safe_field = field_name.replace('"', "_");
    let safe_file = file_name.replace('"', "_");
    body.extend_from_slice(format!("--{boundary}\r\n").as_bytes());
    body.extend_from_slice(
        format!(
            "Content-Disposition: form-data; name=\"{safe_field}\"; filename=\"{safe_file}\"\r\n"
        )
        .as_bytes(),
    );
    body.extend_from_slice(b"Content-Type: application/octet-stream\r\n\r\n");
    body.extend_from_slice(&file_bytes);
    body.extend_from_slice(format!("\r\n--{boundary}--\r\n").as_bytes());

    let referer = format!(
        "https://servicewechat.com/{}/{}/page-frame.html",
        launch.app_id, metadata.app_version
    );
    let Ok(client) = reqwest::Client::builder()
        .redirect(app_redirects(parsed.origin()))
        .timeout(std::time::Duration::from_millis(timeout_ms))
        .build()
    else {
        return BridgeInvokeResult::err("uploadFile:fail client init");
    };
    let mut req = client
        .post(parsed)
        .header("Referer", referer)
        .header(
            "User-Agent",
            "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Mobile/15E148 MicroMessenger/8.0.81(0x18005130) NetType/WIFI Language/zh_CN",
        )
        .header(
            "Content-Type",
            format!("multipart/form-data; boundary={boundary}"),
        )
        .body(body);
    if let Some(headers) = params.get("header").and_then(|v| v.as_object()) {
        for (k, v) in headers {
            if !valid_app_header(k) || k.eq_ignore_ascii_case("content-type") {
                continue;
            }
            if let Some(vs) = value_to_param_string(v) {
                req = req.header(k, vs);
            }
        }
    }
    match req.send().await {
        Ok(resp) => {
            let status = resp.status().as_u16();
            let text = match read_response_bytes_bounded(resp, MAX_TRANSFER_BYTES).await {
                Ok(bytes) => String::from_utf8_lossy(&bytes).into_owned(),
                Err(BoundedReadError::TooLarge) => {
                    return BridgeInvokeResult::err("uploadFile:fail exceed max response size")
                }
                Err(BoundedReadError::Transport(e)) => format!("read error: {e}"),
            };
            BridgeInvokeResult::ok(json!({
                "data": text,
                "statusCode": status,
                "errMsg": "uploadFile:ok"
            }))
        }
        Err(e) => BridgeInvokeResult::err(format!("uploadFile:fail {e}")),
    }
}

fn lookup_package_md5(
    meta: &MiniProgramMetadata,
    package_type: u32,
    module_name: Option<&str>,
) -> Option<String> {
    let target_norm = module_name.map(|m| m.trim_matches('/')).unwrap_or("");
    let is_main = target_norm.is_empty() || target_norm == "__APP__";
    if is_main && package_type == 22 {
        if let Some(hash) = game_plugins::widget_hash(meta) {
            return Some(hash.to_owned());
        }
    }
    if is_main && is_integrated_package_type(package_type) {
        if let Some(w) = meta
            .widgets
            .iter()
            .find(|w| w.package_type == package_type && !w.md5.is_empty())
        {
            return Some(w.md5.clone());
        }
        if package_type == 12 && !meta.without_lib_md5.is_empty() {
            return Some(meta.without_lib_md5.clone());
        }
        if !meta.version_md5.is_empty() {
            return Some(meta.version_md5.clone());
        }
    }
    let matched_mod = meta.modules.iter().find(|m| {
        let name_norm = m.name.trim_matches('/');
        if is_main {
            name_norm.is_empty() || name_norm == "__APP__"
        } else {
            name_norm == target_norm
        }
    });
    if let Some(m) = matched_mod {
        if let Some(w) = m
            .widgets
            .iter()
            .find(|w| w.package_type == package_type && !w.md5.is_empty())
        {
            return Some(w.md5.clone());
        }
        if package_type == 13 && !m.without_lib_md5.is_empty() {
            return Some(m.without_lib_md5.clone());
        }
        if !m.md5.is_empty() {
            return Some(m.md5.clone());
        }
    }
    None
}

fn apply_meta_to_launch(launch: &mut MiniProgramLaunchContext, meta: &MiniProgramMetadata) {
    if launch.app_id.is_empty() && !meta.app_id.is_empty() {
        launch.app_id = meta.app_id.clone();
    }
    if launch.username.is_none() && !meta.username.is_empty() {
        launch.username = Some(meta.username.clone());
    }
    if launch.title.is_none() && !meta.nickname.is_empty() {
        launch.title = Some(meta.nickname.clone());
    }
    if launch.icon_url.is_none() && !meta.icon_url.is_empty() {
        launch.icon_url = Some(meta.icon_url.clone());
    }
}

fn matching_subpackage_roots(package: &MiniProgramPackage, target: &str) -> Vec<String> {
    if runtime::is_mini_game(package) {
        // Only load declared game roots through the isolated game loader.
        return Vec::new();
    }
    package
        .config
        .sub_packages
        .iter()
        .map(|s| s.root.trim_matches('/').to_string())
        .filter(|r| !r.is_empty() && target.starts_with(&format!("{r}/")))
        .collect()
}

fn lookup_main_md5(meta: &MiniProgramMetadata) -> Option<String> {
    if let Some(hash) = game_plugins::widget_hash(meta) {
        return Some(hash.to_owned());
    }
    let main_mod = meta
        .modules
        .iter()
        .find(|m| m.name.is_empty() || m.name == "__APP__");
    if meta.use_module || main_mod.is_some() {
        if let Some(m) = main_mod {
            let prefer_no_lib = m.has_separated_plugins || !m.without_lib_md5.is_empty();
            if prefer_no_lib {
                if let Some(w) = m.widgets.iter().find(|w| w.package_type == 13 && !w.md5.is_empty()) {
                    return Some(w.md5.clone());
                }
                if !m.without_lib_md5.is_empty() {
                    return Some(m.without_lib_md5.clone());
                }
            }
            if let Some(w) = m.widgets.iter().find(|w| !w.md5.is_empty()) {
                return Some(w.md5.clone());
            }
            if !m.md5.is_empty() {
                return Some(m.md5.clone());
            }
            if !m.without_lib_md5.is_empty() {
                return Some(m.without_lib_md5.clone());
            }
        }
    }
    let first_widget = meta
        .modules
        .iter()
        .filter(|m| m.name.is_empty() || m.name == "__APP__")
        .flat_map(|m| m.widgets.iter())
        .chain(meta.widgets.iter())
        .find(|w| !w.md5.is_empty());
    if let Some(w) = first_widget {
        return Some(w.md5.clone());
    }
    if !meta.without_lib_md5.is_empty() {
        return Some(meta.without_lib_md5.clone());
    }
    if !meta.version_md5.is_empty() {
        return Some(meta.version_md5.clone());
    }
    None
}

/// Keep the previous preference order (known main package types, then any
/// plain package, then compressed/patch variants) but retain every candidate
/// so one unusable CDN URL does not mask an alternate package type.
fn main_package_candidates(mut items: Vec<DownloadUrlItem>) -> Vec<DownloadUrlItem> {
    items.sort_by_key(|item| {
        if item.url.is_empty() {
            4
        } else if item.is_zstd || item.is_patch {
            3
        } else if matches!(item.package_type, 0 | 4 | 12 | 14 | 22 | 23) {
            0
        } else {
            1
        }
    });
    items.retain(|item| !item.url.is_empty());
    let mut seen: Vec<String> = Vec::new();
    items.retain(|item| {
        if seen.iter().any(|url| url == &item.url) {
            false
        } else {
            seen.push(item.url.clone());
            true
        }
    });
    items
}

/// Try each distinct URL in priority order until one downloads and verifies.
/// `download_wxapkg_from_cdn_with_progress` enforces the expected MD5 when present.
async fn try_download_main_candidates(
    items: Vec<DownloadUrlItem>,
    app_version: u32,
    attempt_log: &mut Vec<String>,
    progress: Option<&LaunchProgressTracker>,
    should_continue: std::sync::Arc<dyn Fn() -> bool + Send + Sync>,
) -> Option<(Vec<u8>, u32)> {
    for item in main_package_candidates(items) {
        let md5 = (!item.md5.is_empty()).then_some(item.md5.as_str());
        let label = if item.module_name.is_empty() {
            format!("主包(pt={})", item.package_type)
        } else {
            format!("{}(pt={})", item.module_name, item.package_type)
        };
        if let Some(p) = progress {
            p.log(
                "cdn_download",
                format!(
                    "try pt={} module={:?} url={} has_md5={}",
                    item.package_type,
                    item.module_name,
                    sanitize_url_for_log(&item.url),
                    md5.is_some()
                ),
            );
            p.set_stage("downloading", "正在下载小程序主包…", None, Some(&label));
        }
        match download_wxapkg_from_cdn_with_progress(
            &item.url,
            md5,
            || should_continue(),
            |downloaded, total| {
                if let Some(p) = progress {
                    p.update_download(&label, downloaded, total);
                }
            },
        )
        .await
        {
            Ok(raw) => {
                if let Some(p) = progress {
                    p.log(
                        "cdn_download",
                        format!("ok pt={} bytes={}", item.package_type, raw.len()),
                    );
                }
                let resolved_ver = if item.app_version > 0 {
                    item.app_version
                } else {
                    app_version
                };
                return Some((raw, resolved_ver));
            }
            Err(e) => {
                let msg = format!("download(pt={}): {e:#}", item.package_type);
                if let Some(p) = progress {
                    p.log("cdn_download", &msg);
                }
                attempt_log.push(msg);
            }
        }
    }
    None
}

pub(crate) fn main_package_short_candidates(meta: &MiniProgramMetadata) -> Vec<(u32, Option<String>)> {
    let norm_mod = |t: u32, m: Option<String>| {
        if is_integrated_package_type(t) {
            None
        } else {
            m
        }
    };
    let mut short_candidates: Vec<(u32, Option<String>)> = Vec::new();
    let mut push_short = |t: u32, m: Option<String>| {
        let item = (t, norm_mod(t, m));
        if !short_candidates.contains(&item) {
            short_candidates.push(item);
        }
    };
    let main_mod = meta
        .modules
        .iter()
        .find(|m| m.name.is_empty() || m.name == "__APP__");
    if (!(meta.use_module || main_mod.is_some()) || matches!(meta.app_service_type, Some(4 | 19)))
        && game_plugins::widget_hash(meta).is_some()
    {
        push_short(22, None);
    }
    if meta.use_module || main_mod.is_some() {
        if let Some(m) = main_mod {
            for w in &m.widgets {
                if !is_integrated_package_type(w.package_type) {
                    push_short(w.package_type, Some("__APP__".to_string()));
                }
            }
            if m.has_separated_plugins || !m.without_lib_md5.is_empty() {
                push_short(13, Some("__APP__".into()));
                push_short(4, Some("__APP__".into()));
            } else {
                push_short(4, Some("__APP__".into()));
                push_short(13, Some("__APP__".into()));
            }
        } else {
            push_short(4, Some("__APP__".into()));
            push_short(13, Some("__APP__".into()));
        }
        // Only fall back to top-level integrated widgets if modular __APP__ fails.
        if let Some(m) = main_mod {
            for w in &m.widgets {
                if is_integrated_package_type(w.package_type) {
                    push_short(w.package_type, None);
                }
            }
        }
        for w in &meta.widgets {
            push_short(w.package_type, None);
        }
        if meta.has_separated_plugins || !meta.without_lib_md5.is_empty() {
            push_short(12, None);
            push_short(0, None);
        } else {
            push_short(12, None);
            push_short(0, None);
        }
    } else {
        for w in &meta.widgets {
            push_short(w.package_type, None);
        }
        if meta.has_separated_plugins || !meta.without_lib_md5.is_empty() {
            push_short(12, None);
            push_short(0, None);
        } else {
            push_short(0, None);
            push_short(12, None);
        }
    }
    short_candidates
}

async fn fetch_main_package_bytes(
    rpc: &ExtensionRpcSession,
    launch: &MiniProgramLaunchContext,
    meta: &MiniProgramMetadata,
    app_version: u32,
    launch_res: &LaunchActionResult,
    warnings: &[String],
) -> Result<(Vec<u8>, u32)> {
    fetch_main_package_bytes_with_progress(
        rpc,
        launch,
        meta,
        app_version,
        launch_res,
        warnings,
        None,
        std::sync::Arc::new(|| true),
    )
    .await
}

#[allow(clippy::too_many_arguments)]
async fn fetch_main_package_bytes_with_progress(
    rpc: &ExtensionRpcSession,
    launch: &MiniProgramLaunchContext,
    meta: &MiniProgramMetadata,
    app_version: u32,
    launch_res: &LaunchActionResult,
    warnings: &[String],
    progress: Option<&LaunchProgressTracker>,
    should_continue: std::sync::Arc<dyn Fn() -> bool + Send + Sync>,
) -> Result<(Vec<u8>, u32)> {
    let warn_text = |w: &[String]| {
        if w.is_empty() {
            String::new()
        } else {
            format!(" (earlier: {})", w.join("; "))
        }
    };
    let short_candidates = main_package_short_candidates(meta);
    if let Some(p) = progress {
        p.log("fetch_url", format!("candidates={short_candidates:?}"));
    }
    let mut attempt_log: Vec<String> = Vec::new();
    for (package_type, module_name) in &short_candidates {
        ensure!(should_continue(), "小程序启动已取消");
        let md5 = lookup_package_md5(meta, *package_type, module_name.as_deref());
        let has_md5 = md5.is_some();
        match rpc_get_wxa_cdn_download_url(
            rpc,
            CdnDownloadUrlReqSpec {
                app_id: launch.app_id.clone(),
                app_version,
                version_md5: md5.clone(),
                package_type: *package_type,
                module_name: module_name.clone(),
                scene: launch.scene,
            },
        )
        .await
        {
            Ok(res) => {
                let entry = format!(
                    "cdn1139(pt={package_type},mod={module_name:?},md5={has_md5}): ret={} url_len={} zstd_len={}",
                    res.ret,
                    res.url.len(),
                    res.zstd_url.len()
                );
                if let Some(p) = progress {
                    p.log("fetch_url", &entry);
                }
                attempt_log.push(entry);
                if res.url.is_empty() {
                    continue;
                }
                let item = DownloadUrlItem {
                    errcode: res.ret,
                    url: res.url,
                    md5: md5.unwrap_or_default(),
                    app_version,
                    is_patch: false,
                    is_zstd: false,
                    module_name: module_name.clone().unwrap_or_default(),
                    package_type: *package_type,
                    ..Default::default()
                };
                if let Some(found) = try_download_main_candidates(
                    vec![item],
                    app_version,
                    &mut attempt_log,
                    progress,
                    should_continue.clone(),
                )
                .await
                {
                    return Ok(found);
                }
            }
            Err(e) => {
                let entry = format!("cdn1139(pt={package_type},md5={has_md5}): err {e:#}");
                if let Some(p) = progress {
                    p.log("fetch_url", &entry);
                }
                attempt_log.push(entry);
            }
        }
    }

    let attempts: [(&str, DownloadRequestProfile); 2] = [
        (
            "batch-default-src",
            DownloadRequestProfile {
                client_version: None,
                device_type: None,
                session_key_mode: SessionKeyMode::Zero,
                outer_client_version: None,
                outer_scene: Some(0),
                request_source_scene: Some(launch.scene),
            },
        ),
        (
            "batch-ios-src",
            DownloadRequestProfile {
                client_version: Some(WXA_IOS_CLIENT_VERSION),
                device_type: Some("iPhone iOS18.0".into()),
                session_key_mode: SessionKeyMode::Account,
                outer_client_version: Some(WXA_IOS_CLIENT_VERSION as u32),
                outer_scene: Some(launch.scene),
                request_source_scene: Some(launch.scene),
            },
        ),
    ];
    for (label, profile) in attempts {
        ensure!(should_continue(), "小程序启动已取消");
        let specs: Vec<DownloadUrlReqSpec> = short_candidates
            .iter()
            .map(|(t, m)| DownloadUrlReqSpec {
                app_id: launch.app_id.clone(),
                module_name: m.clone(),
                app_version,
                package_type: *t,
                version_type: launch.version_type,
                need_latest_version: false,
                supported_encrypt_version: None,
                username: None,
                need_zstd: false,
                include_uin: false,
                use_real_session_key: matches!(
                    profile.session_key_mode,
                    SessionKeyMode::Account
                ),
            })
            .collect();
        match rpc_batch_get_download_urls_with_profile(rpc, &specs, profile).await {
            Ok(items) => {
                let codes: Vec<i64> = items.iter().map(|i| i.errcode).collect();
                let extra = items
                    .iter()
                    .map(|i| i.extra_fields.as_str())
                    .find(|s| !s.is_empty())
                    .unwrap_or("");
                let entry = format!("{label}: {codes:?} extra[{extra}]");
                if let Some(p) = progress {
                    p.log("fetch_url", &entry);
                }
                attempt_log.push(entry);
                if let Some(found) = try_download_main_candidates(
                    items,
                    app_version,
                    &mut attempt_log,
                    progress,
                    should_continue.clone(),
                )
                .await
                {
                    return Ok(found);
                }
            }
            Err(e) => {
                let entry = format!("{label}: err {e:#}");
                if let Some(p) = progress {
                    p.log("fetch_url", &entry);
                }
                attempt_log.push(entry);
            }
        }
    }

    anyhow::bail!(
        "[download_url] no usable main package for {} v{} (mods {}, launch action={}, attempts {:?}, use_module {}){}",
        launch.app_id,
        app_version,
        meta.modules.len(),
        launch_res.action_code,
        attempt_log,
        meta.use_module,
        warn_text(warnings)
    )
}

/// Only advertise a release after the exact version can be reopened from disk.
/// An unsuccessful check is not the same as a successful "no update".
pub async fn background_check_and_update(
    rpc: std::sync::Arc<ExtensionRpcSession>,
    cache: MiniProgramDiskCache,
    launch: MiniProgramLaunchContext,
    running_version: u32,
) -> Result<Option<u32>> {
    if launch.version_type != 0
        || launch.app_id.is_empty()
        || launch.is_built_in_demo
        || launch.local_wxapkg_base64.is_some()
    {
        return Ok(None);
    }
    let cached_attr = cache.load_attr(Some(&launch.app_id), launch.username.as_deref());
    let new_meta = rpc_wxa_attr_sync_incremental(
        &rpc,
        launch.username.as_deref(),
        Some(&launch.app_id),
        launch.scene,
        cached_attr.as_ref().map(|a| &a.metadata),
    )
    .await?;
    ensure!(new_meta.app_id == launch.app_id, "update identity mismatch");
    let version = new_meta.app_version;
    if version <= running_version {
        // A policy change (including revocation) need not bump the release.
        if version == running_version
            && cached_attr.as_ref().is_some_and(|attr| {
                attr.metadata.app_id == new_meta.app_id
                    && attr.metadata.app_version == version
                    && (attr.metadata.last_attr_version_b64 != new_meta.last_attr_version_b64
                        || attr.metadata.needs_network_sync())
            })
        {
            cache.save_attr(&new_meta)?;
        }
        return Ok(None);
    }
    let expected = lookup_main_md5(&new_meta);
    let read_package =
        || cache.load_package_bytes(&new_meta.app_id, version, None, expected.as_deref());
    let usable = read_package()
        .is_some_and(|raw| MiniProgramPackage::from_raw_wxapkg(&raw, &new_meta.app_id).is_ok());
    if !usable {
        let (raw, resolved) = fetch_main_package_bytes(
            &rpc,
            &launch,
            &new_meta,
            version,
            &LaunchActionResult::default(),
            &[],
        )
        .await?;
        ensure!(resolved == version, "update version mismatch");
        MiniProgramPackage::from_raw_wxapkg(&raw, &new_meta.app_id)?;
        cache.save_package_bytes(&new_meta.app_id, version, None, &raw)?;
        ensure!(
            read_package().is_some(),
            "cached update verification failed"
        );
    }
    cache.save_attr(&new_meta)?;
    Ok(Some(version))
}

async fn fetch_subpackage(
    rpc: &ExtensionRpcSession,
    launch: &MiniProgramLaunchContext,
    meta: &MiniProgramMetadata,
    app_version: u32,
    root: &str,
) -> Result<MiniProgramPackage> {
    fetch_subpackage_cached(rpc, launch, meta, app_version, root, None).await
}

pub async fn fetch_subpackage_cached(
    rpc: &ExtensionRpcSession,
    launch: &MiniProgramLaunchContext,
    meta: &MiniProgramMetadata,
    app_version: u32,
    root: &str,
    cache: Option<&MiniProgramDiskCache>,
) -> Result<MiniProgramPackage> {
    fetch_module(
        rpc,
        launch,
        meta,
        app_version,
        root,
        cache,
        false,
        None,
        std::sync::Arc::new(|| true),
    )
    .await
}

#[allow(clippy::too_many_arguments)]
async fn fetch_subpackage_cached_with_progress(
    rpc: &ExtensionRpcSession,
    launch: &MiniProgramLaunchContext,
    meta: &MiniProgramMetadata,
    app_version: u32,
    root: &str,
    cache: Option<&MiniProgramDiskCache>,
    progress: Option<&LaunchProgressTracker>,
    should_continue: std::sync::Arc<dyn Fn() -> bool + Send + Sync>,
) -> Result<MiniProgramPackage> {
    fetch_module(
        rpc,
        launch,
        meta,
        app_version,
        root,
        cache,
        false,
        progress,
        should_continue,
    )
    .await
}

pub async fn fetch_game_subpackage_cached(
    rpc: &ExtensionRpcSession,
    launch: &MiniProgramLaunchContext,
    meta: &MiniProgramMetadata,
    app_version: u32,
    root: &str,
    cache: Option<&MiniProgramDiskCache>,
) -> Result<MiniProgramPackage> {
    ensure!(
        !launch.is_built_in_demo
            && launch.local_wxapkg_base64.is_none()
            && launch.version_type == 0
            && launch
                .account_username
                .as_deref()
                .is_some_and(|v| !v.trim().is_empty())
            && game_resources::permits(meta, &launch.app_id, app_version, root),
        "missing game subpackage assignment"
    );
    fetch_module(
        rpc,
        launch,
        meta,
        app_version,
        root,
        cache,
        true,
        None,
        std::sync::Arc::new(|| true),
    )
    .await
}

#[allow(clippy::too_many_arguments)]
async fn fetch_module(
    rpc: &ExtensionRpcSession,
    launch: &MiniProgramLaunchContext,
    meta: &MiniProgramMetadata,
    app_version: u32,
    root: &str,
    cache: Option<&MiniProgramDiskCache>,
    game: bool,
    progress: Option<&LaunchProgressTracker>,
    should_continue: std::sync::Arc<dyn Fn() -> bool + Send + Sync>,
) -> Result<MiniProgramPackage> {
    let root_trimmed = root.trim_matches('/');
    let matched_mod = meta
        .modules
        .iter()
        .find(|m| m.name.trim_matches('/') == root_trimmed);
    let exact_module = matched_mod
        .map(|m| m.name.clone())
        .unwrap_or_else(|| root.to_string());

    let mut pkg_types: Vec<u32> = Vec::new();
    if let Some(m) = matched_mod {
        for w in &m.widgets {
            if !pkg_types.contains(&w.package_type) {
                pkg_types.push(w.package_type);
            }
        }
    }
    let default_sub_types: [u32; 4] = if matched_mod
        .is_some_and(|m| m.has_separated_plugins || !m.without_lib_md5.is_empty())
    {
        [13, 4, 14, 23]
    } else {
        [4, 13, 14, 23]
    };
    for pt in default_sub_types {
        if !pkg_types.contains(&pt) {
            pkg_types.push(pt);
        }
    }

    if game {
        pkg_types.retain(|kind| {
            lookup_package_md5(meta, *kind, Some(&exact_module))
                .is_some_and(|hash| hash.len() == 32 && hash.bytes().all(|v| v.is_ascii_hexdigit()))
        });
        ensure!(!pkg_types.is_empty(), "game subpackage is not pinned");
    }
    if let (Some(c), true) = (cache, launch.version_type == 0 && app_version > 0) {
        let expected_md5 = pkg_types
            .iter()
            .find_map(|pt| lookup_package_md5(meta, *pt, Some(&exact_module)));
        if let Some(raw) = c.load_package_bytes(
            &launch.app_id,
            app_version,
            Some(root_trimmed),
            expected_md5.as_deref(),
        ) {
            if let Ok(pkg) = MiniProgramPackage::from_raw_wxapkg(&raw, &launch.app_id) {
                if let Some(p) = progress {
                    p.log("subpackage", format!("cache hit root={root_trimmed} bytes={}", raw.len()));
                }
                return Ok(pkg);
            }
        }
    }

    for &package_type in &pkg_types {
        ensure!(should_continue(), "小程序启动已取消");
        let md5 = lookup_package_md5(meta, package_type, Some(&exact_module));
        if let Ok(res) = rpc_get_wxa_cdn_download_url(
            rpc,
            CdnDownloadUrlReqSpec {
                app_id: launch.app_id.clone(),
                app_version,
                version_md5: md5.clone(),
                package_type,
                module_name: Some(exact_module.clone()),
                scene: launch.scene,
            },
        )
        .await
        {
            ensure!(!game || res.ret == 0, "game package delivery denied");
            if !res.url.is_empty() {
                if let Some(p) = progress {
                    p.log(
                        "subpackage",
                        format!(
                            "cdn1139 root={root_trimmed} pt={package_type} url={}",
                            sanitize_url_for_log(&res.url)
                        ),
                    );
                }
                let raw = download_wxapkg_from_cdn_with_progress(
                    &res.url,
                    md5.as_deref(),
                    || should_continue(),
                    |downloaded, total| {
                        if let Some(p) = progress {
                            p.update_download(root_trimmed, downloaded, total);
                        }
                    },
                )
                .await?;
                let parsed = MiniProgramPackage::from_raw_wxapkg(&raw, &launch.app_id)?;
                if launch.version_type == 0 {
                    if let Some(c) = cache {
                        let _ = c.save_package_bytes(
                            &launch.app_id,
                            app_version,
                            Some(root_trimmed),
                            &raw,
                        );
                    }
                }
                return Ok(parsed);
            }
        }
    }

    let specs: Vec<DownloadUrlReqSpec> = pkg_types
        .iter()
        .chain([0u32].iter())
        .map(|&package_type| DownloadUrlReqSpec {
            app_id: launch.app_id.clone(),
            module_name: Some(exact_module.clone()),
            app_version,
            package_type,
            version_type: launch.version_type,
            need_latest_version: app_version == 0,
            supported_encrypt_version: None,
            username: None,
            need_zstd: false,
            include_uin: false,
            use_real_session_key: false,
        })
        .collect();
    let profile = DownloadRequestProfile {
        request_source_scene: Some(launch.scene),
        ..Default::default()
    };
    let items = rpc_batch_get_download_urls_with_profile(rpc, &specs, profile).await?;
    let item = if game {
        items.iter().find(|item| {
            let Some(digest) = lookup_package_md5(meta, item.package_type, Some(&exact_module))
            else {
                return false;
            };
            item.errcode == 0
                && !item.url.is_empty()
                && !item.is_zstd
                && !item.is_patch
                && item.module_name.trim_matches('/') == root_trimmed
                && (item.app_version == 0 || item.app_version == app_version)
                && specs.iter().any(|v| v.package_type == item.package_type)
                && (item.md5.is_empty() || item.md5.eq_ignore_ascii_case(&digest))
        })
    } else {
        items
            .iter()
            .find(|i| !i.url.is_empty() && !i.is_zstd)
            .or_else(|| items.iter().find(|i| !i.url.is_empty()))
    }
    .ok_or_else(|| anyhow::anyhow!("no usable download url for subpackage {root}"))?;
    let expected = if game {
        lookup_package_md5(meta, item.package_type, Some(&exact_module))
    } else {
        (!item.md5.is_empty()).then(|| item.md5.clone())
    };
    let raw = download_wxapkg_from_cdn(&item.url, expected.as_deref()).await?;
    let package = MiniProgramPackage::from_raw_wxapkg(&raw, &launch.app_id)?;
    if launch.version_type == 0 {
        if let Some(c) = cache {
            let _ = c.save_package_bytes(&launch.app_id, app_version, Some(root_trimmed), &raw);
        }
    }
    Ok(package)
}

fn cached_plugin_package(
    plugin: &WxaPluginInfo,
    cache: Option<&MiniProgramDiskCache>,
) -> Option<MiniProgramPackage> {
    let provider = plugin.provider.trim();
    let raw = cache?.load_package_bytes(
        provider,
        plugin.inner_version,
        Some("__PLUGINCODE__"),
        (!plugin.md5.is_empty()).then_some(plugin.md5.as_str()),
    )?;
    MiniProgramPackage::from_raw_wxapkg(&raw, provider).ok()
}

/// Download (or load from disk cache) a WeChat Mini Program plugin (`__PLUGINCODE__`, `package_type = 6`).
pub async fn fetch_plugin_package_cached(
    rpc: &ExtensionRpcSession,
    launch: &MiniProgramLaunchContext,
    plugin: &WxaPluginInfo,
    cache: Option<&MiniProgramDiskCache>,
) -> Result<MiniProgramPackage> {
    let provider = plugin.provider.trim();
    ensure!(!provider.is_empty(), "plugin provider appid is empty");
    let expected_md5 = (!plugin.md5.is_empty()).then_some(plugin.md5.as_str());

    if let Some(pkg) = cached_plugin_package(plugin, cache) {
        return Ok(pkg);
    }

    async fn resolve_plugin_url(
        rpc: &ExtensionRpcSession,
        launch: &MiniProgramLaunchContext,
        plugin: &WxaPluginInfo,
        provider: &str,
        version: u32,
        expected_md5: Option<&str>,
    ) -> Result<(String, Option<String>, u32)> {
        let is_ext = crate::runtime::is_extended_lib_provider(provider);
        let candidates: Vec<(u32, Option<&str>)> = if is_ext {
            vec![
                (6, Some("__PLUGINCODE__")),
                (16, Some("__PLUGINCODE__")),
                (0, None),
            ]
        } else {
            vec![(6, Some("__PLUGINCODE__"))]
        };
        let profiles: [DownloadRequestProfile; 2] = [
            DownloadRequestProfile {
                client_version: None,
                device_type: None,
                session_key_mode: SessionKeyMode::Zero,
                outer_client_version: None,
                outer_scene: Some(0),
                request_source_scene: Some(launch.scene),
            },
            DownloadRequestProfile {
                client_version: Some(WXA_IOS_CLIENT_VERSION),
                device_type: Some("iPhone iOS18.0".into()),
                session_key_mode: SessionKeyMode::Account,
                outer_client_version: Some(WXA_IOS_CLIENT_VERSION as u32),
                outer_scene: Some(launch.scene),
                request_source_scene: Some(launch.scene),
            },
        ];

        let mut last_err: Option<anyhow::Error> = None;
        for (package_type, module_name) in candidates {
            if version > 0 {
                if let Ok(res) = rpc_get_wxa_cdn_download_url(
                    rpc,
                    CdnDownloadUrlReqSpec {
                        app_id: provider.to_string(),
                        app_version: version,
                        version_md5: expected_md5.map(str::to_string),
                        package_type,
                        module_name: module_name.map(str::to_string),
                        scene: launch.scene,
                    },
                )
                .await
                {
                    if res.ret == 0 && !res.url.is_empty() {
                        return Ok((res.url, expected_md5.map(str::to_string), version));
                    }
                }
            }
            let specs = vec![DownloadUrlReqSpec {
                app_id: provider.to_string(),
                module_name: module_name.map(str::to_string),
                app_version: version,
                package_type,
                version_type: 0,
                need_latest_version: version == 0,
                supported_encrypt_version: None,
                username: None,
                need_zstd: false,
                include_uin: false,
                use_real_session_key: false,
            }];
            for profile in profiles.iter().cloned() {
                match rpc_batch_get_download_urls_with_profile(rpc, &specs, profile).await {
                    Ok(items) => {
                        if let Some(found) = items
                            .into_iter()
                            .find(|item| game_plugins::matching_download(plugin, item))
                            .map(|item| {
                                let md5 = expected_md5
                                    .map(str::to_string)
                                    .or_else(|| (!item.md5.is_empty()).then_some(item.md5));
                                let resolved_ver = if version > 0 {
                                    version
                                } else {
                                    item.app_version
                                };
                                (item.url, md5, resolved_ver)
                            })
                        {
                            return Ok(found);
                        }
                    }
                    Err(e) => {
                        last_err = Some(e);
                    }
                }
            }
        }
        Err(last_err
            .unwrap_or_else(|| anyhow::anyhow!("no download url for plugin {provider} v{version}")))
    }

    let mut effective_plugin = plugin.clone();
    let (url, dl_md5, mut save_version) = match resolve_plugin_url(
        rpc,
        launch,
        &effective_plugin,
        provider,
        plugin.inner_version,
        expected_md5,
    )
    .await
    {
        Ok(found) => found,
        Err(first_err) if plugin.inner_version == 0 => {
            if let Ok(synced) = rpc_wxa_attr_sync(rpc, None, Some(provider), launch.scene).await {
                if synced.app_version > 0 {
                    effective_plugin.inner_version = synced.app_version;
                    if let Some(pkg) = cached_plugin_package(&effective_plugin, cache) {
                        return Ok(pkg);
                    }
                    let synced_md5 = (!synced.version_md5.is_empty())
                        .then_some(synced.version_md5.as_str())
                        .or_else(|| {
                            (!synced.without_lib_md5.is_empty())
                                .then_some(synced.without_lib_md5.as_str())
                        })
                        .or_else(|| {
                            synced
                                .widgets
                                .iter()
                                .find(|w| !w.md5.is_empty())
                                .map(|w| w.md5.as_str())
                        })
                        .or(expected_md5);
                    resolve_plugin_url(
                        rpc,
                        launch,
                        &effective_plugin,
                        provider,
                        synced.app_version,
                        synced_md5,
                    )
                    .await?
                } else {
                    return Err(first_err);
                }
            } else {
                return Err(first_err);
            }
        }
        Err(err) => return Err(err),
    };
    if save_version == 0 {
        save_version = effective_plugin.inner_version;
    }

    let raw = download_wxapkg_from_cdn(&url, dl_md5.as_deref()).await?;
    let package = MiniProgramPackage::from_raw_wxapkg(&raw, provider)?;
    if save_version > 0 {
        if let Some(c) = cache {
            let _ =
                c.save_package_bytes(provider, save_version, Some("__PLUGINCODE__"), &raw);
        }
    }
    Ok(package)
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BridgeInvokeResult {
    pub ok: bool,
    pub result: Value,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl BridgeInvokeResult {
    pub fn ok(result: Value) -> Self {
        Self {
            ok: true,
            result,
            error: None,
        }
    }

    pub fn err(msg: impl Into<String>) -> Self {
        let msg = msg.into();
        Self {
            ok: false,
            result: json!({ "errMsg": msg }),
            error: Some(msg),
        }
    }
}

pub(crate) fn parse_phone_auth_data(data_utf8: &str) -> (String, PhoneAuthPayload) {
    let root: Value = serde_json::from_str(data_utf8).unwrap_or(Value::Null);
    let inner: Value = match root.get("data") {
        Some(Value::String(s)) => serde_json::from_str(s).unwrap_or(Value::Null),
        Some(v @ Value::Object(_)) => v.clone(),
        _ => Value::Null,
    };
    if [&root, &inner].iter().any(|layer| {
        ["err_no", "err_code", "errcode", "errno", "ret"]
            .iter()
            .any(|key| layer.get(key).is_some_and(|v| v.as_i64() != Some(0)))
    }) {
        return (String::new(), PhoneAuthPayload::default());
    }
    let first_non_empty = |objs: &[&Value], keys: &[&str]| -> String {
        for obj in objs {
            for k in keys {
                if let Some(s) = obj.get(*k).and_then(|v| v.as_str()) {
                    if !s.is_empty() {
                        return s.to_string();
                    }
                }
            }
        }
        String::new()
    };
    let mobile = first_non_empty(
        &[&inner, &root],
        &["mobile", "phoneNumber", "purePhoneNumber"],
    );
    let payload = PhoneAuthPayload {
        code: first_non_empty(&[&root, &inner], &["code"]),
        encrypted_data: first_non_empty(&[&root, &inner], &["encryptedData", "encrypted_data"]),
        iv: first_non_empty(&[&root, &inner], &["iv"]),
        cloud_id: first_non_empty(&[&root, &inner], &["cloud_id", "cloudID"]),
    };
    (mobile, payload)
}

pub fn payload_to_event_detail(payload: &PhoneAuthPayload) -> Value {
    let mut obj = serde_json::Map::new();
    obj.insert("errMsg".to_string(), json!("getPhoneNumber:ok"));
    if !payload.code.is_empty() {
        obj.insert("code".to_string(), json!(payload.code));
    }
    if !payload.encrypted_data.is_empty() {
        obj.insert("encryptedData".to_string(), json!(payload.encrypted_data));
    }
    if !payload.iv.is_empty() {
        obj.insert("iv".to_string(), json!(payload.iv));
    }
    if !payload.cloud_id.is_empty() {
        obj.insert("cloudID".to_string(), json!(payload.cloud_id));
        obj.insert("cloud_id".to_string(), json!(payload.cloud_id));
    }
    Value::Object(obj)
}

/// Prepare a Mini Program one-click phone number authorization prompt via `CGI 1141`.
pub async fn prepare_phone_auth(
    launch: &MiniProgramLaunchContext,
    metadata: &MiniProgramMetadata,
    rpc: Option<&ExtensionRpcSession>,
) -> std::result::Result<(Value, PendingPhoneAuth), BridgeInvokeResult> {
    prepare_phone_auth_for_open_type(launch, metadata, rpc, false).await
}

/// Prepare a Mini Program one-click phone number authorization prompt via `CGI 1141`,
/// supporting both `getPhoneNumber` (`is_realtime == false`) and `getRealtimePhoneNumber`
/// (`is_realtime == true`).
pub async fn prepare_phone_auth_for_open_type(
    launch: &MiniProgramLaunchContext,
    metadata: &MiniProgramMetadata,
    rpc: Option<&ExtensionRpcSession>,
    is_realtime: bool,
) -> std::result::Result<(Value, PendingPhoneAuth), BridgeInvokeResult> {
    if launch.local_wxapkg_base64.is_some() {
        return Err(BridgeInvokeResult::err(
            "getPhoneNumber:fail local package offline",
        ));
    }
    let token = format!(
        "pa_{}",
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0)
    );
    let fallback_name = if !metadata.nickname.is_empty() {
        metadata.nickname.clone()
    } else {
        launch
            .title
            .clone()
            .or_else(|| launch.source_display_name.clone())
            .unwrap_or_else(|| "微信小程序".to_string())
    };
    let fallback_icon = if !metadata.icon_url.is_empty() {
        metadata.icon_url.clone()
    } else {
        launch.icon_url.clone().unwrap_or_default()
    };

    if launch.is_built_in_demo {
        let payload = PhoneAuthPayload {
            code: format!("demo_phone_code_{}", launch.app_id),
            encrypted_data: "demo_encrypted_phone_data".to_string(),
            iv: "demo_phone_iv".to_string(),
            cloud_id: String::new(),
        };
        let ui = json!({
            "token": token,
            "appName": fallback_name,
            "appIconUrl": fallback_icon,
            "maskedMobile": "138****0000",
            "subLabel": "微信绑定号码",
            "errMsg": "getPhoneNumberPrepare:ok",
        });
        return Ok((ui, PendingPhoneAuth::Ready { token, payload }));
    }

    let Some(rpc) = rpc else {
        return Err(BridgeInvokeResult::err("getPhoneNumber:fail offline"));
    };
    let res = rpc_js_get_user_wx_phone_ex(
        rpc,
        &launch.app_id,
        is_realtime,
        launch.version_type,
        launch.scene,
    )
    .await
    .map_err(|e| BridgeInvokeResult::err(format!("getPhoneNumber:fail {e}")))?;

    let app_name = if !res.app_name.is_empty() {
        res.app_name.clone()
    } else {
        fallback_name
    };
    let app_icon_url = if !res.app_icon_url.is_empty() {
        res.app_icon_url.clone()
    } else {
        fallback_icon
    };

    let (parsed_mobile, parsed_payload) = parse_phone_auth_data(&res.data_utf8);
    let masked = mask_mobile_number(&parsed_mobile);
    let masked_mobile = if masked.is_empty() {
        "微信绑定手机号".to_string()
    } else {
        masked
    };

    if res.errcode == 0 && parsed_payload.usable() {
        let ui = json!({
            "token": token,
            "appName": app_name,
            "appIconUrl": app_icon_url,
            "maskedMobile": masked_mobile,
            "subLabel": "微信绑定号码",
            "errMsg": "getPhoneNumberPrepare:ok",
        });
        Ok((
            ui,
            PendingPhoneAuth::Ready {
                token,
                payload: parsed_payload,
            },
        ))
    } else if res.errcode == -12000 || (res.errcode == 0 && !parsed_mobile.is_empty()) {
        if !res.scope.is_empty() && res.scope != "scope.userPhoneNumber" {
            return Err(BridgeInvokeResult::err(
                "getPhoneNumber:fail scope mismatch",
            ));
        }
        let scope = "scope.userPhoneNumber".to_string();
        let ui = json!({
            "token": token,
            "appName": app_name,
            "appIconUrl": app_icon_url,
            "maskedMobile": masked_mobile,
            "subLabel": "微信绑定号码",
            "errMsg": "getPhoneNumberPrepare:ok",
        });
        Ok((
            ui,
            PendingPhoneAuth::NeedsScopeConfirm {
                token,
                scope,
                is_realtime,
            },
        ))
    } else {
        Err(BridgeInvokeResult::err(format!(
            "getPhoneNumber:fail ({}) {}",
            res.errcode, res.errmsg
        )))
    }
}

/// Complete or cancel a prepared `getPhoneNumber` authorization prompt.
pub async fn confirm_phone_auth(
    launch: &MiniProgramLaunchContext,
    rpc: Option<&ExtensionRpcSession>,
    pending: PendingPhoneAuth,
    allow: bool,
) -> BridgeInvokeResult {
    if !allow {
        return BridgeInvokeResult {
            ok: false,
            result: json!({
                "errMsg": "getPhoneNumber:fail user deny",
                "errno": 1400001
            }),
            error: Some("user deny".to_string()),
        };
    }
    match pending {
        PendingPhoneAuth::Ready { payload, .. } => payload.into_reply(),
        PendingPhoneAuth::NeedsScopeConfirm {
            scope, is_realtime, ..
        } => {
            if scope != "scope.userPhoneNumber" {
                return BridgeInvokeResult::err("getPhoneNumber:fail scope mismatch");
            }
            let Some(rpc) = rpc else {
                return BridgeInvokeResult::err("getPhoneNumber:fail offline");
            };
            if !matches!(
                rpc_js_authorize_confirm(
                    rpc,
                    &launch.app_id,
                    std::slice::from_ref(&scope),
                    true,
                    launch.version_type,
                    launch.scene,
                )
                .await,
                Ok((0, _))
            ) {
                return BridgeInvokeResult::err("getPhoneNumber:fail authorization not confirmed");
            }

            // The confirmed request is single-use. Do not replay an
            // ambiguous result or turn an empty body into a success.
            match rpc_js_get_user_wx_phone_ex(
                rpc,
                &launch.app_id,
                is_realtime,
                launch.version_type,
                launch.scene,
            )
            .await
            {
                Ok(res) if res.errcode == 0 => parse_phone_auth_data(&res.data_utf8).1.into_reply(),
                Ok(res) => {
                    BridgeInvokeResult::err(format!("getPhoneNumber:fail ({})", res.errcode))
                }
                Err(_) => BridgeInvokeResult::err("getPhoneNumber:fail request unavailable"),
            }
        }
    }
}

fn looks_like_exact_app_id(q: &str) -> bool {
    q.starts_with("wx") && q.len() == 18 && q[2..].chars().all(|c| c.is_ascii_hexdigit())
}

fn looks_like_exact_username(q: &str) -> bool {
    q.starts_with("gh_") && q.ends_with("@app") && q.len() > 7
}

fn now_unix_secs() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

async fn get_or_refresh_h5_auth(
    rpc: &ExtensionRpcSession,
    auth_cache: &std::sync::Mutex<Option<H5AuthSession>>,
    force_refresh: bool,
) -> Result<H5AuthSession> {
    if !force_refresh {
        let now = now_unix_secs();
        if let Ok(guard) = auth_cache.lock() {
            if let Some(cached) = guard.as_ref() {
                if cached.is_valid(now) {
                    return Ok(cached.clone());
                }
            }
        }
    }
    let fresh = protocol::rpc_h5_auth(rpc).await?;
    if let Ok(mut guard) = auth_cache.lock() {
        *guard = Some(fresh.clone());
    }
    Ok(fresh)
}

fn format_search_stage_err(stage: &str, err: &anyhow::Error) -> String {
    let msg = format!("{err:#}");
    let brief: String = msg.chars().take(140).collect();
    format!("{stage}({brief})")
}

#[allow(clippy::too_many_arguments)]
async fn search_via_transfer_target(
    rpc: &ExtensionRpcSession,
    auth_cache: &std::sync::Mutex<Option<H5AuthSession>>,
    scope: &str,
    target_cgi_id: u32,
    target_url: &str,
    query: &str,
    offset: u32,
    scene: u32,
    search_id: &str,
    session_id: &str,
) -> Result<MiniProgramSearchPage> {
    let req_json = if target_cgi_id == u32::from(CGI_MM_PC_WEB_SEARCH) {
        protocol::build_wxa_pc_search_json(query, offset, scene, search_id, session_id)
    } else {
        protocol::build_wxa_search_json(query, offset, scene, search_id, session_id)
    };
    let mut auth = get_or_refresh_h5_auth(rpc, auth_cache, false).await?;
    let mut reply = protocol::rpc_h5_ext_transfer(
        rpc,
        &auth,
        scope,
        target_cgi_id,
        target_url,
        &req_json,
        false,
        H5_TRANSFER_CONTROL_DEFAULT,
    )
    .await?;

    let token_rejected = reply.ret != 0
        && (reply.err_msg.to_ascii_lowercase().contains("token")
            || reply.err_msg.to_ascii_lowercase().contains("auth")
            || reply.ret == -1);
    if token_rejected {
        auth = get_or_refresh_h5_auth(rpc, auth_cache, true).await?;
        reply = protocol::rpc_h5_ext_transfer(
            rpc,
            &auth,
            scope,
            target_cgi_id,
            target_url,
            &req_json,
            false,
            H5_TRANSFER_CONTROL_DEFAULT,
        )
        .await?;
    }

    if reply.ret != 0 {
        reply = protocol::rpc_h5_ext_transfer(
            rpc,
            &auth,
            scope,
            target_cgi_id,
            target_url,
            &req_json,
            false,
            0,
        )
        .await?;
    }

    if reply.ret != 0 {
        reply = protocol::rpc_h5_ext_transfer(
            rpc,
            &auth,
            scope,
            target_cgi_id,
            target_url,
            &req_json,
            true,
            0,
        )
        .await?;
    }

    ensure!(
        reply.ret == 0,
        "transfer({target_cgi_id},ret={},err={})",
        reply.ret,
        reply.err_msg
    );
    if let Some((code, msg)) = protocol::inspect_search_json_error(&reply.resp_json) {
        anyhow::bail!("transfer_json({target_cgi_id},ret={code},err={msg})");
    }
    Ok(protocol::parse_miniprogram_search_json(
        &reply.resp_json,
        offset,
    ))
}

fn merge_search_pages(dst: &mut Option<MiniProgramSearchPage>, src: MiniProgramSearchPage) {
    let Some(existing) = dst else {
        *dst = Some(src);
        return;
    };
    if existing.search_id.is_empty() && !src.search_id.is_empty() {
        existing.search_id = src.search_id;
    }
    if existing.items.is_empty() {
        existing.next_offset = src.next_offset;
        existing.has_more = src.has_more;
    } else if src.has_more {
        existing.has_more = true;
    }
    for item in src.items {
        let dup = existing.items.iter().any(|e| {
            (!item.app_id.is_empty() && e.app_id == item.app_id)
                || (!item.username.is_empty() && e.username == item.username)
        });
        if !dup {
            existing.items.push(item);
        }
    }
}

/// Search WeChat Mini Programs online via `h5auth` + `h5exttransfer` (`mmpcwebsearch` primary,
/// `accountwebsearch` / `accountweappsugsearch` / `weappsugsearch` secondary), with direct
/// `WebSearchRequest` fallback (`searchsuggestion` / `mmpcwebsearch`), exact `AppID`/`gh_id`
/// lookup, and `batchwxaattrsync` icon/title enrichment.
pub async fn search_miniprograms(
    rpc: &ExtensionRpcSession,
    auth_cache: &std::sync::Mutex<Option<H5AuthSession>>,
    query: &str,
    offset: u32,
    search_id: &str,
    session_id: &str,
    cache_dir: Option<&std::path::Path>,
) -> Result<MiniProgramSearchPage> {
    let trimmed = query.trim();
    if trimmed.is_empty() {
        return Ok(MiniProgramSearchPage::default());
    }

    let disk_cache = cache_dir.map(MiniProgramDiskCache::new);
    let mut exact_item: Option<MiniProgramSearchItem> = None;
    if offset == 0 && (looks_like_exact_app_id(trimmed) || looks_like_exact_username(trimmed)) {
        let (aid, uname) = if looks_like_exact_app_id(trimmed) {
            (Some(trimmed), None)
        } else {
            (None, Some(trimmed))
        };
        if let Ok(meta) = rpc_wxa_attr_sync(rpc, uname, aid, 1005).await {
            if !meta.app_id.is_empty() || !meta.username.is_empty() {
                if let Some(ref c) = disk_cache {
                    let _ = c.save_attr(&meta);
                }
                exact_item = Some(MiniProgramSearchItem {
                    app_id: meta.app_id,
                    username: meta.username,
                    nickname: meta.nickname,
                    icon_url: meta.icon_url,
                    description: meta.signature,
                    page_path: String::new(),
                    category: String::new(),
                    score: String::new(),
                    app_version: meta.app_version,
                    source_tag: "精确匹配".to_string(),
                });
            }
        }
    }

    let mut page: Option<MiniProgramSearchPage> = None;
    let mut fatal_err: Option<anyhow::Error> = None;
    let mut errors: Vec<String> = Vec::new();

    // 1. Primary: full-network vertical Mini Program search (`mmpcwebsearch`, CGI 6423).
    match search_via_transfer_target(
        rpc,
        auth_cache,
        "search",
        u32::from(CGI_MM_PC_WEB_SEARCH),
        PATH_MM_PC_WEB_SEARCH,
        trimmed,
        offset,
        WXA_SEARCH_SCENE_S1S_VERTICAL,
        search_id,
        session_id,
    )
    .await
    {
        Ok(p) => merge_search_pages(&mut page, p),
        Err(e) => {
            errors.push(format_search_stage_err("pc_transfer", &e));
            if wechat_ext_rpc::is_session_rejected_any(&e) && fatal_err.is_none() {
                fatal_err = Some(e);
            }
        }
    }

    // 2. Secondary: `accountwebsearch` (CGI 13348), also run when primary yielded < 5 items.
    if page.as_ref().is_none_or(|p| p.items.len() < 5) {
        match search_via_transfer_target(
            rpc,
            auth_cache,
            "wxSearchWeappRec",
            u32::from(CGI_ACCOUNT_WEB_SEARCH),
            PATH_ACCOUNT_WEB_SEARCH,
            trimmed,
            offset,
            WXA_SEARCH_SCENE_WXAPP,
            search_id,
            session_id,
        )
        .await
        {
            Ok(p) => merge_search_pages(&mut page, p),
            Err(e) => {
                errors.push(format_search_stage_err("acc_transfer", &e));
                if wechat_ext_rpc::is_session_rejected_any(&e) && fatal_err.is_none() {
                    fatal_err = Some(e);
                }
            }
        }
    }

    // 3. Fallback 1: WeApp suggestion CGIs via `h5exttransfer` when still empty.
    if page.as_ref().is_none_or(|p| p.items.is_empty()) {
        for (stage, scope, cgi_id, path) in [
            (
                "acc_sug_transfer",
                "wxSearchWeappRec",
                u32::from(CGI_ACCOUNT_SUG_SEARCH),
                PATH_ACCOUNT_SUG_SEARCH,
            ),
            (
                "weapp_sug_transfer",
                "wxSearchWeappSug",
                u32::from(CGI_WEAPP_SUG_SEARCH),
                PATH_WEAPP_SUG_SEARCH,
            ),
        ] {
            match search_via_transfer_target(
                rpc,
                auth_cache,
                scope,
                cgi_id,
                path,
                trimmed,
                offset,
                WXA_SEARCH_SCENE_WXAPP,
                search_id,
                session_id,
            )
            .await
            {
                Ok(p) => {
                    let has_items = !p.items.is_empty();
                    merge_search_pages(&mut page, p);
                    if has_items {
                        break;
                    }
                }
                Err(e) => {
                    errors.push(format_search_stage_err(stage, &e));
                    if wechat_ext_rpc::is_session_rejected_any(&e) && fatal_err.is_none() {
                        fatal_err = Some(e);
                    }
                }
            }
        }
    }

    // 4. Fallback 2: direct protobuf `WebSearchRequest` RPC on `mmsearch-bin`.
    if page.as_ref().is_none_or(|p| p.items.is_empty()) {
        for (stage, cgi_id, path, scene) in [
            (
                "direct_sug",
                CGI_SEARCH_SUGGESTION,
                PATH_SEARCH_SUGGESTION,
                WXA_SEARCH_SCENE_S1S_VERTICAL,
            ),
            (
                "direct_pc",
                CGI_MM_PC_WEB_SEARCH,
                PATH_MM_PC_WEB_SEARCH,
                WXA_SEARCH_SCENE_S1S_VERTICAL,
            ),
        ] {
            match protocol::rpc_web_search_direct(
                rpc,
                cgi_id,
                path,
                trimmed,
                offset,
                WXA_SEARCH_BUSINESS_TYPE,
                scene,
                search_id,
                session_id,
            )
            .await
            {
                Ok((resp_off, json_str, resp_more)) => {
                    let mut parsed = protocol::parse_miniprogram_search_json(&json_str, offset);
                    if resp_off > parsed.next_offset {
                        parsed.next_offset = resp_off;
                    }
                    if !parsed.items.is_empty() && resp_more {
                        parsed.has_more = true;
                    }
                    let has_items = !parsed.items.is_empty();
                    merge_search_pages(&mut page, parsed);
                    if has_items {
                        break;
                    }
                }
                Err(e) => {
                    errors.push(format_search_stage_err(stage, &e));
                    if wechat_ext_rpc::is_session_rejected_any(&e) && fatal_err.is_none() {
                        fatal_err = Some(e);
                    }
                }
            }
        }
    }

    let mut out = match page {
        Some(p) => p,
        None => {
            if let Some(exact) = exact_item.take() {
                return Ok(MiniProgramSearchPage {
                    items: vec![exact],
                    search_id: search_id.to_string(),
                    next_offset: 1,
                    has_more: false,
                });
            }
            if let Some(fatal) = fatal_err {
                return Err(fatal);
            }
            return Err(anyhow::anyhow!(
                "搜索请求被拒绝: {}",
                if errors.is_empty() {
                    "miniprogram_search_failed".to_string()
                } else {
                    errors.join("; ")
                }
            ));
        }
    };

    if let Some(exact) = exact_item {
        out.items.retain(|item| {
            (exact.app_id.is_empty() || item.app_id != exact.app_id)
                && (exact.username.is_empty() || item.username != exact.username)
        });
        out.items.insert(0, exact);
    }

    // Enrich missing app_id / nickname / icon_url from disk cache first, then batchwxaattrsync.
    let mut batch_reqs = Vec::new();
    for item in &mut out.items {
        let needs_fill =
            item.app_id.is_empty() || item.icon_url.is_empty() || item.nickname.is_empty();
        if !needs_fill {
            continue;
        }
        if let Some(ref c) = disk_cache {
            let cached = c.load_attr(
                (!item.app_id.is_empty()).then_some(item.app_id.as_str()),
                (!item.username.is_empty()).then_some(item.username.as_str()),
            );
            if let Some(entry) = cached {
                let m = entry.metadata;
                if item.app_id.is_empty() && !m.app_id.is_empty() {
                    item.app_id = m.app_id;
                }
                if item.username.is_empty() && !m.username.is_empty() {
                    item.username = m.username;
                }
                if item.nickname.is_empty() && !m.nickname.is_empty() {
                    item.nickname = m.nickname;
                }
                if item.icon_url.is_empty() && !m.icon_url.is_empty() {
                    item.icon_url = m.icon_url;
                }
                if item.description.is_empty() && !m.signature.is_empty() {
                    item.description = m.signature;
                }
                if item.app_version == 0 && m.app_version != 0 {
                    item.app_version = m.app_version;
                }
            }
        }
        let still_needs =
            item.app_id.is_empty() || item.icon_url.is_empty() || item.nickname.is_empty();
        if still_needs
            && batch_reqs.len() < 20
            && (!item.username.is_empty() || !item.app_id.is_empty())
        {
            batch_reqs.push(BatchWxaAttrSyncReqItem {
                username: (!item.username.is_empty()).then(|| item.username.clone()),
                app_id: (!item.app_id.is_empty()).then(|| item.app_id.clone()),
                last_attr_version: None,
            });
        }
    }

    for chunk in batch_reqs.chunks(10) {
        if let Ok(resolved) = rpc_batch_wxa_attr_sync(rpc, chunk).await {
            for meta in resolved {
                if let Some(ref c) = disk_cache {
                    let _ = c.save_attr(&meta);
                }
                for item in &mut out.items {
                    let matches = (!meta.app_id.is_empty() && item.app_id == meta.app_id)
                        || (!meta.username.is_empty() && item.username == meta.username);
                    if !matches {
                        continue;
                    }
                    if item.app_id.is_empty() && !meta.app_id.is_empty() {
                        item.app_id = meta.app_id.clone();
                    }
                    if item.username.is_empty() && !meta.username.is_empty() {
                        item.username = meta.username.clone();
                    }
                    if item.nickname.is_empty() && !meta.nickname.is_empty() {
                        item.nickname = meta.nickname.clone();
                    }
                    if item.icon_url.is_empty() && !meta.icon_url.is_empty() {
                        item.icon_url = meta.icon_url.clone();
                    }
                    if item.description.is_empty() && !meta.signature.is_empty() {
                        item.description = meta.signature.clone();
                    }
                    if item.app_version == 0 && meta.app_version != 0 {
                        item.app_version = meta.app_version;
                    }
                }
            }
        }
    }

    Ok(out)
}

const WXARUNTIME_GETUUID_URL: &str = "https://open.weixin.qq.com/wxaruntime/Getuuid";
const WXARUNTIME_GETQRCODE_URL: &str = "https://open.weixin.qq.com/wxaruntime/Getqrcode";
const WXARUNTIME_QRCONNECT_URL: &str = "https://long.open.weixin.qq.com/wxaruntime/qrconnect";

/// Build the `POST /wxaruntime/Getuuid` request payload matching `WeChatAppEx Framework`.
///
/// Note: `"rumtimeAppid"` is the exact spelling expected by WeChat's `wxaruntime` endpoint,
/// and its value is `WXA_RUNTIME_APP_ID` while `appid` / `miniprogramAppID` hold the Mini Program AppID.
/// Both `req_data`, `invokeData`, and `args` are serialized as JSON strings.
pub fn build_wxaruntime_getuuid_body(
    app_id: &str,
    session_id: &str,
    api_name: &str,
    args: &Value,
) -> Value {
    let args_str = args
        .as_str()
        .map(ToOwned::to_owned)
        .unwrap_or_else(|| serde_json::to_string(args).unwrap_or_else(|_| "{}".to_string()));
    let invoke_data_obj = json!({
        "miniprogramAppID": app_id,
        "name": api_name,
        "isBridgedJsApi": true,
        "transitiveData": "",
        "jsapiType": "appservice",
        "args": args_str
    });
    let invoke_data_str = serde_json::to_string(&invoke_data_obj).unwrap_or_default();
    let req_data_obj = json!({
        "rumtimeAppid": WXA_RUNTIME_APP_ID,
        "runtimeTicket": "Test",
        "runtimeSessionId": session_id,
        "pathType": 1,
        "invokeData": invoke_data_str
    });
    let req_data_str = serde_json::to_string(&req_data_obj).unwrap_or_default();
    json!({
        "appid": app_id,
        "req_data": req_data_str
    })
}

/// Parse `GET /wxaruntime/qrconnect` response body (JSON or JS assignment like `wx.errcode=405;`).
pub fn parse_wxaruntime_qrconnect_body(raw: &str) -> (i64, Option<String>) {
    let trimmed = raw.trim();
    if let Ok(val) = serde_json::from_str::<Value>(trimmed) {
        let mut codes = ["retCode", "retcode", "errcode", "wx_errcode"]
            .iter()
            .filter_map(|name| val.get(name));
        let Some(code) = codes.next().and_then(Value::as_i64) else {
            return (-1, None);
        };
        if !codes.all(|value| value.as_i64() == Some(code)) {
            return (-1, None);
        }
        let transitive = val
            .get("transitiveData")
            .or_else(|| val.get("transitive_data"))
            .or_else(|| val.get("data").and_then(|d| d.get("transitiveData")))
            .and_then(|v| v.as_str())
            .map(ToOwned::to_owned);
        return (code, transitive);
    }

    // Parse complete assignments only. A partial number or a marker in an
    // error page/string must not be interpreted as a payment result.
    let mut code = None;
    let mut transitive = None;
    for part in trimmed.split(';').map(str::trim).filter(|p| !p.is_empty()) {
        let Some((name, value)) = part.split_once('=') else {
            return (-1, None);
        };
        let key = name.trim().strip_prefix("window.").unwrap_or(name.trim());
        let value = value.trim();
        match key {
            "wx.errcode" | "wx_errcode" if code.is_none() => {
                let Ok(parsed) = value.parse::<i64>() else {
                    return (-1, None);
                };
                code = Some(parsed);
            }
            "wx.transitiveData" | "wx_transitiveData" if transitive.is_none() => {
                let Some(text) = serde_json::from_str::<String>(value).ok().or_else(|| {
                    let text = value.strip_prefix('\'')?.strip_suffix('\'')?;
                    (!text.contains(['\'', '\\'])).then(|| text.to_owned())
                }) else {
                    return (-1, None);
                };
                transitive = Some(text);
            }
            _ => return (-1, None),
        }
    }
    (code.unwrap_or(-1), transitive)
}

fn extract_uuid_from_json(val: &Value) -> Option<String> {
    val.get("uuid")
        .or_else(|| val.get("data").and_then(|d| d.get("uuid")))
        .and_then(|v| v.as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToOwned::to_owned)
}

async fn prepare_wxaruntime_payment(
    launch: &MiniProgramLaunchContext,
    rpc: Option<&ExtensionRpcSession>,
    params: &Value,
) -> BridgeInvokeResult {
    let Some(rpc) =
        rpc.filter(|_| !launch.is_built_in_demo && launch.local_wxapkg_base64.is_none())
    else {
        return BridgeInvokeResult::err("requestPayment:fail not logged in");
    };
    let app_id = launch.app_id.trim();
    if app_id.is_empty() {
        return BridgeInvokeResult::err("requestPayment:fail missing appId");
    }
    let api_name = params
        .get("apiName")
        .and_then(|v| v.as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("requestPayment");
    if !matches!(
        api_name,
        "requestPayment" | "requestOrderPayment" | "requestCommonPayment"
    ) {
        return BridgeInvokeResult::err("requestPayment:fail unsupported method");
    }
    let args = params
        .get("args")
        .cloned()
        .unwrap_or_else(|| params.clone());

    let session_id = match rpc_get_runtime_session(rpc, WXA_RUNTIME_APP_ID).await {
        Ok(sid) if !sid.is_empty() => sid,
        _ => return BridgeInvokeResult::err("requestPayment:fail session unavailable"),
    };

    let Ok(client) = reqwest::Client::builder()
        .redirect(reqwest::redirect::Policy::none())
        .timeout(std::time::Duration::from_secs(15))
        .build()
    else {
        return BridgeInvokeResult::err("requestPayment:fail http client init");
    };

    let body = build_wxaruntime_getuuid_body(app_id, &session_id, api_name, &args);
    let payload = serde_json::to_vec(&body).unwrap_or_default();
    let uuid = match client
        .post(WXARUNTIME_GETUUID_URL)
        .query(&[("session_id", session_id.as_str())])
        .header(reqwest::header::CONTENT_TYPE, "application/json")
        .body(payload)
        .send()
        .await
    {
        Ok(resp)
            if resp.status().is_success()
                && !resp.content_length().is_some_and(|l| l > 64 * 1024) =>
        {
            read_response_bytes_bounded(resp, 64 * 1024)
                .await
                .ok()
                .and_then(|bytes| serde_json::from_slice::<Value>(&bytes).ok())
                .and_then(|value| extract_uuid_from_json(&value))
        }
        _ => None,
    };
    let Some(uuid) = uuid.filter(|value| value.len() <= 512) else {
        return BridgeInvokeResult::err("requestPayment:fail payment session unavailable");
    };

    let qr_payload = serde_json::to_vec(&json!({
        "appid": app_id,
        "uuid": uuid
    }))
    .unwrap_or_default();
    let qr_resp = match client
        .post(WXARUNTIME_GETQRCODE_URL)
        .query(&[("session_id", session_id.as_str())])
        .header(reqwest::header::CONTENT_TYPE, "application/json")
        .body(qr_payload)
        .send()
        .await
    {
        Ok(r) if r.status().is_success() && !r.content_length().is_some_and(|l| l > 4 * 1024 * 1024) => r,
        _ => return BridgeInvokeResult::err("requestPayment:fail qr unavailable"),
    };

    let content_type = qr_resp
        .headers()
        .get(reqwest::header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("")
        .to_ascii_lowercase();
    let Ok(qr_bytes) = read_response_bytes_bounded(qr_resp, 4 * 1024 * 1024).await else {
        return BridgeInvokeResult::err("requestPayment:fail qr unavailable");
    };

    let is_image = content_type.starts_with("image/")
        || qr_bytes.starts_with(b"\x89PNG")
        || qr_bytes.starts_with(b"\xff\xd8\xff");
    let mut qr_code_base64 = String::new();
    let mut qr_url = String::new();

    if is_image {
        let mime = if qr_bytes.starts_with(b"\xff\xd8\xff") {
            "image/jpeg"
        } else {
            "image/png"
        };
        qr_code_base64 = format!("data:{mime};base64,{}", STANDARD.encode(&qr_bytes));
    } else if let Ok(json_val) = serde_json::from_slice::<Value>(&qr_bytes) {
        if let Some(b64) = json_val
            .get("qr_code_base64")
            .or_else(|| json_val.get("qrcode"))
            .or_else(|| json_val.get("data").and_then(|d| d.get("qr_code_base64")))
            .or_else(|| json_val.get("data").and_then(|d| d.get("qrcode")))
            .and_then(|v| v.as_str())
        {
            qr_code_base64 = b64.trim().to_string();
        }
        if let Some(url) = json_val
            .get("qr_url")
            .or_else(|| json_val.get("url"))
            .or_else(|| json_val.get("data").and_then(|d| d.get("qr_url")))
            .or_else(|| json_val.get("data").and_then(|d| d.get("url")))
            .and_then(|v| v.as_str())
        {
            qr_url = url.trim().to_string();
        }
    }

    if qr_code_base64.is_empty() && qr_url.is_empty() {
        return BridgeInvokeResult::err("requestPayment:fail getqrcode empty payload");
    }

    BridgeInvokeResult::ok(json!({
        "uuid": uuid,
        "qrCodeBase64": qr_code_base64,
        "qrUrl": qr_url
    }))
}

async fn poll_wxaruntime_payment(params: &Value) -> BridgeInvokeResult {
    let uuid = params
        .get("uuid")
        .and_then(|v| v.as_str())
        .map(str::trim)
        .unwrap_or("");
    if uuid.is_empty() {
        return BridgeInvokeResult::err("requestPayment:fail missing uuid");
    }
    let last = params.get("last").and_then(|v| v.as_i64());

    let Ok(client) = reqwest::Client::builder()
        .redirect(reqwest::redirect::Policy::none())
        .timeout(std::time::Duration::from_secs(30))
        .build()
    else {
        return BridgeInvokeResult::err("requestPayment:fail http client init");
    };

    let mut req = client
        .get(WXARUNTIME_QRCONNECT_URL)
        .query(&[("uuid", uuid)]);
    if let Some(last_code) = last {
        req = req.query(&[("last", last_code.to_string())]);
    }

    let text = match req.send().await {
        Ok(resp)
            if resp.status().is_success()
                && !resp.content_length().is_some_and(|l| l > 64 * 1024) =>
        {
            match read_response_bytes_bounded(resp, 64 * 1024).await {
                Ok(bytes) => String::from_utf8_lossy(&bytes).into_owned(),
                Err(BoundedReadError::TooLarge) => {
                    return BridgeInvokeResult::err("requestPayment:fail invalid status")
                }
                Err(BoundedReadError::Transport(_)) => {
                    return BridgeInvokeResult::err("requestPayment:fail status unavailable")
                }
            }
        }
        _ => return BridgeInvokeResult::err("requestPayment:fail status unavailable"),
    };
    let (ret_code, transitive_data) = parse_wxaruntime_qrconnect_body(&text);
    if ret_code < 0 {
        return BridgeInvokeResult::err("requestPayment:fail invalid status");
    }
    let status = match ret_code {
        405 => "paid",
        404 => "scanned",
        402 => "expired",
        403 => "cancelled",
        _ => "waiting",
    };

    BridgeInvokeResult::ok(json!({
        "status": status,
        "retCode": ret_code,
        "transitiveData": transitive_data
    }))
}

#[cfg(test)]
mod refresh_session_tests {
    use super::*;

    #[tokio::test]
    async fn refresh_session_and_check_session_return_ok_with_positive_expire_in() {
        let launch = MiniProgramLaunchContext {
            is_built_in_demo: true,
            ..Default::default()
        };
        let meta = MiniProgramMetadata::default();
        for method in ["refreshSession", "checkSession"] {
            let res = invoke_stateless_bridge(&launch, &meta, None, method, &json!({}))
                .await
                .expect("bridge method should be handled");
            assert!(res.ok, "{method} should succeed");
            assert_eq!(
                res.result.get("errMsg").and_then(|v| v.as_str()),
                Some(format!("{method}:ok").as_str())
            );
            let expire_in = res
                .result
                .get("expireIn")
                .and_then(|v| v.as_u64())
                .unwrap_or(0);
            assert!(expire_in > 0, "{method} expireIn must be positive");
        }
    }

    #[tokio::test]
    async fn verify_plugin_and_batch_get_contact_return_ok_shapes() {
        let launch = MiniProgramLaunchContext {
            is_built_in_demo: true,
            ..Default::default()
        };
        let meta = MiniProgramMetadata {
            plugins: vec![crate::protocol::WxaPluginInfo {
                provider: "wx123".into(),
                inner_version: 2,
                ..Default::default()
            }],
            ..Default::default()
        };
        for unavailable in [
            json!({"provider": "wx_unknown", "inner_version": 2}),
            json!({"provider": "wx123", "inner_version": "3"}),
            json!({"provider": "wx123", "inner_version": "invalid"}),
        ] {
            let rejected = invoke_stateless_bridge(
                &launch,
                &meta,
                None,
                "verifyPlugin",
                &json!({ "data": { "plugins": [unavailable] } }),
            )
            .await
            .unwrap();
            assert!(!rejected.ok);
        }
        let vp = invoke_stateless_bridge(
            &launch,
            &meta,
            None,
            "verifyPlugin",
            &json!({ "data": { "plugins": [{ "provider": "wx123", "inner_version": 2 }] } }),
        )
        .await
        .expect("verifyPlugin should be handled");
        assert!(vp.ok);
        assert_eq!(
            vp.result.get("errMsg").and_then(|v| v.as_str()),
            Some("verifyPlugin:ok")
        );

        let bgc = invoke_stateless_bridge(
            &launch,
            &meta,
            None,
            "batchGetContact",
            &json!({ "appIds": ["wx123"] }),
        )
        .await
        .expect("batchGetContact should be handled");
        assert!(bgc.ok);
        assert_eq!(
            bgc.result.get("errMsg").and_then(|v| v.as_str()),
            Some("batchGetContact:ok")
        );
    }

    #[tokio::test]
    async fn read_response_bytes_bounded_enforces_limit_on_chunked_stream() {
        use tokio::io::AsyncWriteExt;

        let listener = tokio::net::TcpListener::bind(("127.0.0.1", 0))
            .await
            .expect("bind loopback");
        let addr = listener.local_addr().expect("local addr");

        let server = tokio::spawn(async move {
            for oversized in [false, true] {
                let (mut stream, _) = listener.accept().await.expect("accept");
                let mut req_buf = [0u8; 512];
                let _ = tokio::io::AsyncReadExt::read(&mut stream, &mut req_buf).await;
                stream
                    .write_all(b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n")
                    .await
                    .unwrap();
                let payload = if oversized { vec![b'x'; 2048] } else { vec![b'a'; 512] };
                let header = format!("{:X}\r\n", payload.len());
                stream.write_all(header.as_bytes()).await.unwrap();
                stream.write_all(&payload).await.unwrap();
                stream.write_all(b"\r\n0\r\n\r\n").await.unwrap();
                let _ = stream.shutdown().await;
            }
        });

        let endpoint = format!("{}://{}", "http", addr);
        let client = reqwest::Client::new();

        let ok_resp = client.get(&endpoint).send().await.expect("first get");
        assert!(ok_resp.content_length().is_none());
        let bytes = read_response_bytes_bounded(ok_resp, 1024)
            .await
            .expect("512-byte chunked body within 1024 limit");
        assert_eq!(bytes.len(), 512);

        let big_resp = client.get(&endpoint).send().await.expect("second get");
        assert!(big_resp.content_length().is_none());
        assert!(matches!(
            read_response_bytes_bounded(big_resp, 1024).await,
            Err(BoundedReadError::TooLarge)
        ));

        server.await.unwrap();
    }
}
