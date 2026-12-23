//! Verified WeChat Mini Program CGI protocol encoders, decoders, and async RPC callers.
//!
//! CGI IDs and protobuf field numbers are verified against WeChat 4.2.1 (`WeChatAppEx Framework`
//! and `wechat.arm64.dylib`).

use anyhow::{ensure, Context, Result};
use serde::{Deserialize, Serialize};
use std::borrow::Cow;
use wechat_ext_rpc::{ExtensionRpcSession, ExtensionService, ExtensionServiceRejected};
use wechat_protocol::{protobuf as p, wire, AccountState, MAX_MESSAGE_BYTES};

pub const CGI_WXA_ATTR_SYNC: u16 = 1151;
pub const PATH_WXA_ATTR_SYNC: &str = "/cgi-bin/mmbiz-bin/wxaattr/wxaattrsync";

pub const CGI_LAUNCH_WXA_APP: u16 = 1122;
pub const PATH_LAUNCH_WXA_APP: &str = "/cgi-bin/mmbiz-bin/wxaattr/launchwxaapp";

pub const CGI_BATCH_GET_DOWNLOAD_URL: u16 = 1713;
pub const PATH_BATCH_GET_DOWNLOAD_URL: &str = "/cgi-bin/mmbiz-bin/wxaapp/batchgetwxadownloadurl";

pub const CGI_GET_WXA_CDN_DOWNLOAD_URL: u16 = 1139;
pub const PATH_GET_WXA_CDN_DOWNLOAD_URL: &str = "/cgi-bin/mmbiz-bin/wxaapp/getwxacdndownloadurl";

pub const CGI_JS_LOGIN: u16 = 1029;
pub const PATH_JS_LOGIN: &str = "/cgi-bin/mmbiz-bin/js-login";

pub const CGI_JS_AUTHORIZE: u16 = 1157;
pub const PATH_JS_AUTHORIZE: &str = "/cgi-bin/mmbiz-bin/js-authorize";

pub const CGI_JS_AUTHORIZE_CONFIRM: u16 = 1158;
pub const PATH_JS_AUTHORIZE_CONFIRM: &str = "/cgi-bin/mmbiz-bin/js-authorize-confirm";

pub const CGI_WXA_GET_AUTH_INFO: u16 = 1115;
pub const PATH_WXA_GET_AUTH_INFO: &str = "/cgi-bin/mmbiz-bin/wxaapp_getauthinfo";

pub const CGI_JS_OPERATE_WX_DATA: u16 = 1133;
pub const PATH_JS_OPERATE_WX_DATA: &str = "/cgi-bin/mmbiz-bin/js-operatewxdata";

pub const CGI_JS_GET_USER_WX_PHONE: u16 = 1141;
pub const PATH_JS_GET_USER_WX_PHONE: &str = "/cgi-bin/mmbiz-bin/js-getuserwxphone";

pub const CGI_JS_REFRESH_SESSION: u16 = 1196;
pub const PATH_JS_REFRESH_SESSION: &str = "/cgi-bin/mmbiz-bin/js-refreshsession";

pub const CGI_GET_WXA_USAGE_RECORD: u16 = 1148;
pub const PATH_GET_WXA_USAGE_RECORD: &str = "/cgi-bin/mmbiz-bin/wxaapp/getwxausagerecord";

pub const CGI_UPDATE_WXA_USAGE_RECORD: u16 = 1149;
pub const PATH_UPDATE_WXA_USAGE_RECORD: &str = "/cgi-bin/mmbiz-bin/wxaapp/updatewxausagerecord";

pub const CGI_BATCH_WXA_ATTR_SYNC: u16 = 1192;
pub const PATH_BATCH_WXA_ATTR_SYNC: &str = "/cgi-bin/mmbiz-bin/wxaattr/batchwxaattrsync";

pub const CGI_WXA_CHECK_SHORT_LINK: u16 = 4428;
pub const PATH_WXA_CHECK_SHORT_LINK: &str = "/cgi-bin/mmbiz-bin/wxaapp/wxaapp_checkshortlink";

pub const CGI_JSAPI_PREVERIFY: u16 = 1093;
pub const PATH_JSAPI_PREVERIFY: &str = "/cgi-bin/mmbiz-bin/jsapi-preverify";

pub const CGI_GET_RUNTIME_SESSION: u16 = 3540;
pub const PATH_GET_RUNTIME_SESSION: &str = "/cgi-bin/mmbiz-bin/wxabusiness/getruntimesession";
pub const CGI_LAUNCH_BIZ_WXA_APP: u16 = 1268;
pub const PATH_LAUNCH_BIZ_WXA_APP: &str = "/cgi-bin/mmbiz-bin/wxabusiness/launchbizwxaapp";
pub const WXA_RUNTIME_APP_ID: &str = "wxd7f003a9a2679061";

pub use wechat_ext_rpc::{
    H5_AUTH_CGI as CGI_H5_AUTH, H5_AUTH_CONTEXT, H5_AUTH_PATH as PATH_H5_AUTH,
};

pub const CGI_H5_EXT_TRANSFER: u16 = 6673;
pub const PATH_H5_EXT_TRANSFER: &str = "/cgi-bin/micromsg-bin/transfer/h5exttransfer";

pub const CGI_MM_PC_WEB_SEARCH: u16 = 6423;
pub const PATH_MM_PC_WEB_SEARCH: &str = "/cgi-bin/mmsearch-bin/mmpcwebsearch";

pub const CGI_SEARCH_SUGGESTION: u16 = 1161;
pub const PATH_SEARCH_SUGGESTION: &str = "/cgi-bin/mmsearch-bin/searchsuggestion";

pub const CGI_ACCOUNT_WEB_SEARCH: u16 = 13348;
pub const PATH_ACCOUNT_WEB_SEARCH: &str = "/cgi-bin/mmsearch-bin/accountwebsearch";

pub const CGI_ACCOUNT_SUG_SEARCH: u16 = 19524;
pub const PATH_ACCOUNT_SUG_SEARCH: &str = "/cgi-bin/mmsearch-bin/accountweappsugsearch";

pub const CGI_WEAPP_SUG_SEARCH: u16 = 23542;
pub const PATH_WEAPP_SUG_SEARCH: &str = "/cgi-bin/mmsearch-bin/weappsugsearch";

pub const WXA_SEARCH_BUSINESS_TYPE: u64 = 262208;
pub const WXA_SEARCH_SCENE_GLOBAL: u32 = 3;
pub const WXA_SEARCH_SCENE_WXAPP: u32 = 201;
pub const WXA_SEARCH_SCENE_S1S_VERTICAL: u32 = 22;
pub const WXA_SEARCH_CLI_VERSION: u32 = 80214302;
/// `H5ExtTransferRequest` field 6 `jsapi_control_byte` (`channels.rs:23`).
pub const H5_TRANSFER_CONTROL_DEFAULT: u64 = 400;
/// `H5ExtTransferRequest` field 5 `h5_url` for WebSearch (`wechat.arm64.dylib` `0x20fa6d4`).
pub const H5_SEARCH_URL: &str = "weixin://resourceid/Search";

/// One downloadable package variant advertised in `WxaAppVersionInfo.widget_list`.
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct WxaWidgetInfo {
    #[serde(default)]
    pub package_type: u32,
    #[serde(default)]
    pub md5: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct WxaModuleInfo {
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub md5: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub without_lib_md5: String,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub has_separated_plugins: bool,
    #[serde(default)]
    pub independent: bool,
    #[serde(default)]
    pub widgets: Vec<WxaWidgetInfo>,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct WxaPluginInfo {
    #[serde(default)]
    pub provider: String,
    #[serde(default)]
    pub inner_version: u32,
    #[serde(default)]
    pub md5: String,
    #[serde(default)]
    pub prefix_path: String,
    /// Only set for an explicit, well-formed automatic assignment in a game widget.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub resolve_latest: bool,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub version_desc: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct MiniProgramMetadata {
    #[serde(default)]
    pub app_id: String,
    #[serde(default)]
    pub username: String,
    #[serde(default)]
    pub nickname: String,
    #[serde(default)]
    pub icon_url: String,
    #[serde(default)]
    pub signature: String,
    #[serde(default)]
    pub app_version: u32,
    #[serde(default)]
    pub version_md5: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub without_lib_md5: String,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub has_separated_plugins: bool,
    #[serde(default)]
    pub modules: Vec<WxaModuleInfo>,
    #[serde(default)]
    pub widgets: Vec<WxaWidgetInfo>,
    #[serde(default)]
    pub plugins: Vec<WxaPluginInfo>,
    /// Only a version-metadata response can set this field. None marks an old
    /// cache; Some([]) is a current response without game plugin assignments.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub game_plugin_grants: Option<Vec<WxaPluginInfo>>,
    /// None also covers old caches that wrote gamePluginGrants:[] without
    /// ever inspecting the integrated game widget's separated_plugin_list.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub game_widget_plugins: Option<Vec<WxaPluginInfo>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub app_service_type: Option<u32>,
    /// Local, allowlisted outcomes for the host. Never serialize into the attr cache.
    #[serde(skip)]
    pub game_plugin_status: std::collections::BTreeMap<String, &'static str>,
    #[serde(default)]
    pub request_domains: Vec<String>,
    #[serde(default)]
    pub ws_request_domains: Vec<String>,
    #[serde(default)]
    pub upload_domains: Vec<String>,
    #[serde(default)]
    pub download_domains: Vec<String>,
    #[serde(default)]
    pub biz_domains: Vec<String>,
    #[serde(default)]
    pub tcp_domains: Vec<String>,
    #[serde(default)]
    pub udp_domains: Vec<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub open_url_domains: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub stable_pass_through_info_json: Option<String>,
    #[serde(default)]
    pub open_id: Option<String>,
    #[serde(default)]
    pub use_module: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_attr_version_b64: Option<String>,
    /// Older caches discarded nested WxaAppInfo.Network lists. Distinguish
    /// them from a current, legitimately empty authorization response.
    #[serde(default)]
    pub network_policy_synced: bool,
}

impl MiniProgramMetadata {
    pub(crate) fn needs_network_sync(&self) -> bool {
        !self.network_policy_synced
            && self.request_domains.is_empty()
            && self.ws_request_domains.is_empty()
            && self.download_domains.is_empty()
            && self.upload_domains.is_empty()
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct LaunchActionResult {
    pub action_code: u32,
    pub open_url: String,
    pub alert_title: String,
    pub alert_msg: String,
    pub open_id: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct DownloadUrlItem {
    pub errcode: i64,
    pub url: String,
    pub md5: String,
    pub app_version: u32,
    pub is_patch: bool,
    pub is_zstd: bool,
    pub module_name: String,
    pub package_type: u32,
    #[serde(default)]
    pub package_app_id: String,
    #[serde(default)]
    pub package_version_type: Option<u32>,
    #[serde(default)]
    pub extra_fields: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct JsLoginResult {
    pub errcode: i64,
    pub errmsg: String,
    pub code: String,
    pub app_name: String,
    pub app_icon_url: String,
    pub open_id: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct WxaAuthItem {
    pub scope: String,
    #[serde(default)]
    pub scope_desc: String,
    pub state: u32,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct WxaGetAuthInfoResult {
    pub errcode: i64,
    pub errmsg: String,
    pub items: Vec<WxaAuthItem>,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct JsRefreshSessionResult {
    pub errcode: i64,
    pub errmsg: String,
    pub session_expire_in: u32,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct JsAuthorizeResult {
    pub errcode: i64,
    pub errmsg: String,
    pub scopes: Vec<WxaAuthItem>,
    pub app_name: String,
    pub app_icon_url: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct JsOperateWxDataResult {
    pub errcode: i64,
    pub errmsg: String,
    pub data_utf8: String,
    #[serde(default)]
    pub scope: String,
    #[serde(default)]
    pub scope_desc: String,
    #[serde(default)]
    pub app_name: String,
    #[serde(default)]
    pub app_icon_url: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct WxaUsageRecordItem {
    pub username: String,
    pub app_id: String,
    pub update_time: u32,
    pub version_type: u32,
    pub app_version: u32,
    pub is_star: bool,
    #[serde(default)]
    pub nickname: String,
    #[serde(default)]
    pub icon_url: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct WxaUsageRecordList {
    pub errcode: i64,
    pub errmsg: String,
    pub starred: Vec<WxaUsageRecordItem>,
    pub recent: Vec<WxaUsageRecordItem>,
}

fn opt_str(fields: &[p::Field], number: u32) -> Result<Option<String>> {
    match p::optional_data(fields, number)? {
        Some(raw) if !raw.is_empty() => Ok(Some(String::from_utf8_lossy(raw).into_owned())),
        _ => Ok(None),
    }
}

fn opt_u64(fields: &[p::Field], number: u32) -> Result<Option<u64>> {
    match p::optional(fields, number)? {
        Some(p::Value::Varint(v)) => Ok(Some(*v)),
        _ => Ok(None),
    }
}

/// Encode `WxaAttrSyncRequest` (CGI 1151), optionally passing `last_attr_version` for incremental sync.
pub fn encode_wxa_attr_sync_request_with_version(
    account: &AccountState,
    username: Option<&str>,
    app_id: Option<&str>,
    scene: u32,
    last_attr_version: Option<&[u8]>,
) -> Result<Vec<u8>> {
    let base = wire::base_request(&account.device, account.uin, 0)?;
    let src = p::message(&[p::uint(1, u64::from(scene)), p::uint(2, 0)])?;
    let mut parts = vec![p::bytes(1, &base)];
    match (
        username.filter(|s| !s.is_empty()),
        app_id.filter(|s| !s.is_empty()),
    ) {
        (Some(user), _) => parts.push(p::bytes(2, user.as_bytes())),
        (None, Some(id)) => parts.push(p::bytes(4, id.as_bytes())),
        (None, None) => {}
    }
    parts.push(p::bytes(3, last_attr_version.unwrap_or(b"")));
    parts.push(p::bytes(7, &src));
    p::message(&parts)
}

/// Encode `WxaAttrSyncRequest` (CGI 1151) for a cold sync.
pub fn encode_wxa_attr_sync_request(
    account: &AccountState,
    username: Option<&str>,
    app_id: Option<&str>,
    scene: u32,
) -> Result<Vec<u8>> {
    encode_wxa_attr_sync_request_with_version(account, username, app_id, scene, None)
}

pub fn decode_wxa_attr_sync_response(raw: &[u8]) -> Result<MiniProgramMetadata> {
    decode_wxa_attr_sync_response_merging(raw, None)
}

pub fn decode_wxa_attr_sync_response_merging(
    raw: &[u8],
    base: Option<&MiniProgramMetadata>,
) -> Result<MiniProgramMetadata> {
    use base64::{engine::general_purpose::STANDARD, Engine as _};

    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "wxa_reply_too_large");
    let fields = p::decode(raw)?;
    ExtensionServiceRejected::check(ExtensionService::MiniProgram, p::base_code(&fields)?)?;

    let mut meta = base.cloned().unwrap_or_default();
    if let Some(ver_bytes) = p::optional_data(&fields, 2)? {
        if !ver_bytes.is_empty() {
            meta.last_attr_version_b64 = Some(STANDARD.encode(ver_bytes));
        }
    }
    for field in fields.iter().filter(|f| f.number == 3) {
        if let p::Value::Bytes(kv_raw) = &field.value {
            let kv = p::decode(kv_raw)?;
            let k = opt_str(&kv, 1)?.unwrap_or_default();
            let v = opt_str(&kv, 2)?.unwrap_or_default();
            apply_attr_kv(&mut meta, &k, &v);
        }
    }
    if meta.username.is_empty() {
        if let Some(u) = opt_str(&fields, 4)? {
            meta.username = u;
        }
    }
    if meta.app_id.is_empty() {
        if let Some(a) = opt_str(&fields, 5)? {
            meta.app_id = a;
        }
    }
    if base.is_none() && meta.app_version > 0 {
        meta.network_policy_synced = true;
    }
    Ok(meta)
}

fn uint32(value: &serde_json::Value) -> Option<u32> {
    let n = value.as_u64().or_else(|| value.as_str()?.parse().ok())?;
    n.try_into().ok()
}

fn widget_list(v: &serde_json::Value) -> Option<&Vec<serde_json::Value>> {
    v.get("widget_list")
        .or_else(|| v.get("widgetList"))
        .or_else(|| v.get("WidgetList"))?
        .as_array()
}

fn widget_type(widget: &serde_json::Value) -> Option<u32> {
    let mut values = ["package_type", "packageType", "PackageType"]
        .iter()
        .filter_map(|key| widget.get(*key));
    let kind = uint32(values.next()?)?;
    values.all(|v| uint32(v) == Some(kind)).then_some(kind)
}

fn parse_page_widget_plugins(v: &serde_json::Value) -> Vec<WxaPluginInfo> {
    let mut out = Vec::new();
    let Some(widgets) = widget_list(v) else {
        return out;
    };
    for widget in widgets {
        if widget_type(widget) == Some(22) {
            continue;
        }
        for pl in parse_plugin_rows(widget, PluginRows::Page) {
            if !out.iter().any(|existing: &WxaPluginInfo| existing.provider == pl.provider) {
                out.push(pl);
            }
        }
    }
    out
}

fn game_widget_plugins(v: &serde_json::Value) -> Vec<WxaPluginInfo> {
    let records: Vec<_> = widget_list(v)
        .into_iter()
        .flatten()
        .filter(|widget| widget_type(widget) == Some(22))
        .flat_map(|widget| parse_plugin_rows(widget, PluginRows::GameWidget))
        .take(129)
        .collect();
    if records.len() <= 128 {
        records
    } else {
        Vec::new()
    }
}

fn parse_widgets(v: &serde_json::Value) -> Vec<WxaWidgetInfo> {
    let Some(list) = widget_list(v) else {
        return Vec::new();
    };
    list.iter()
        .map(|w| WxaWidgetInfo {
            package_type: widget_type(w).unwrap_or(0),
            md5: w
                .get("wxapkg_md5")
                .or_else(|| w.get("md5"))
                .or_else(|| w.get("PackageMD5"))
                .and_then(|x| x.as_str())
                .unwrap_or_default()
                .to_string(),
        })
        .collect()
}

fn json_truthy(v: &serde_json::Value) -> bool {
    v.as_bool()
        .or_else(|| v.as_u64().map(|n| n != 0))
        .or_else(|| v.as_str().map(|s| matches!(s, "1" | "true")))
        .unwrap_or(false)
}

#[derive(Clone, Copy)]
enum PluginRows {
    Page,
    Game,
    GameWidget,
}

fn parse_client_js_ext_plugins(v: &serde_json::Value) -> Vec<WxaPluginInfo> {
    let Some(raw) = v
        .get("client_js_ext_info")
        .or_else(|| v.get("clientJsExtInfo"))
        .or_else(|| v.get("ClientJsExtInfo"))
    else {
        return Vec::new();
    };
    let owned;
    let ext_val = if let Some(s) = raw.as_str() {
        let Ok(parsed) = serde_json::from_str::<serde_json::Value>(s) else {
            return Vec::new();
        };
        owned = parsed;
        &owned
    } else {
        raw
    };
    parse_plugin_rows(ext_val, PluginRows::Page)
}

fn merge_plugin_info(list: &mut Vec<WxaPluginInfo>, incoming: WxaPluginInfo) {
    if let Some(existing) = list.iter_mut().find(|p| p.provider == incoming.provider) {
        if existing.inner_version == 0 && incoming.inner_version > 0 {
            existing.inner_version = incoming.inner_version;
        }
        if existing.md5.is_empty() && !incoming.md5.is_empty() {
            existing.md5 = incoming.md5;
        }
        if existing.prefix_path.is_empty() && !incoming.prefix_path.is_empty() {
            existing.prefix_path = incoming.prefix_path;
        }
    } else {
        list.push(incoming);
    }
}

fn parse_plugin_rows(val: &serde_json::Value, kind: PluginRows) -> Vec<WxaPluginInfo> {
    let game = !matches!(kind, PluginRows::Page);
    let widget = matches!(kind, PluginRows::GameWidget);
    let mut out = Vec::new();
    let fields: &[&str] = if widget {
        &[
            "separated_plugin_list",
            "separatedPluginList",
            "SeparatedPluginList",
        ]
    } else if game {
        &[
            "game_plugin_list",
            "gamePluginList",
            "GamePluginList",
            "gamePlugins",
        ]
    } else {
        &[
            "separated_plugin_list",
            "separatedPluginList",
            "SeparatedPluginList",
            "plugin_info_list",
            "PluginInfoList",
            "call_plugin_info",
            "callPluginInfo",
        ]
    };
    for &key in fields {
        let items: Vec<_> = match val.get(key) {
            Some(serde_json::Value::Array(values)) => values.iter().collect(),
            Some(serde_json::Value::Object(values)) if game => values.values().collect(),
            _ => continue,
        };
        if game && items.len() > 128 {
            continue;
        }
        for item in items {
            let provider = item
                .get("provider")
                .or_else(|| item.get("Provider"))
                .or_else(|| item.get("plugin_id"))
                .or_else(|| item.get("pluginId"))
                .or_else(|| item.get("appid"))
                .or_else(|| item.get("appId"))
                .or_else(|| item.get("app_id"))
                .and_then(|v| v.as_str())
                .unwrap_or_default()
                .trim()
                .to_string();
            if provider.is_empty() {
                continue;
            }
            let inner_version = item
                .get("inner_version")
                .or_else(|| item.get("innerVersion"))
                .or_else(|| item.get("InnerVersion"))
                .or_else(|| item.get("version"))
                .or_else(|| item.get("Version"))
                .and_then(|v| {
                    v.as_u64()
                        .or_else(|| v.as_str().and_then(|s| s.parse().ok()))
                })
                .and_then(|n| u32::try_from(n).ok())
                .unwrap_or(0);
            let md5 = item
                .get("md5")
                .or_else(|| item.get("Md5"))
                .or_else(|| item.get("MD5"))
                .or_else(|| {
                    game.then(|| item.get("PackageMD5").or_else(|| item.get("wxapkg_md5")))
                        .flatten()
                })
                .and_then(|v| v.as_str())
                .unwrap_or_default()
                .to_string();
            // A release may spell these fields as in its other package
            // descriptors. Never use field order to resolve conflicting pins.
            let conflict = game
                && ([
                    "provider",
                    "Provider",
                    "plugin_id",
                    "pluginId",
                    "appid",
                    "appId",
                    "app_id",
                ]
                .iter()
                .filter_map(|key| item.get(*key))
                .any(|v| v.as_str() != Some(provider.as_str()))
                    || ["md5", "Md5", "MD5", "PackageMD5", "wxapkg_md5"]
                        .iter()
                        .filter_map(|key| item.get(*key))
                        .any(|v| !v.as_str().is_some_and(|d| d.eq_ignore_ascii_case(&md5)))
                    || ["inner_version", "innerVersion", "InnerVersion"]
                        .iter()
                        .filter_map(|key| item.get(*key))
                        .any(|v| {
                            v.as_u64().or_else(|| v.as_str()?.parse().ok())
                                != Some(inner_version as u64)
                        }));
            let prefix_path = item
                .get("prefix_path")
                .or_else(|| item.get("prefixPath"))
                .or_else(|| item.get("PrefixPath"))
                .and_then(|v| v.as_str())
                .unwrap_or_default()
                .to_string();
            let conflict = conflict
                || (widget
                    && (!["inner_version", "innerVersion", "InnerVersion"]
                        .iter()
                        .any(|key| item.get(*key).and_then(uint32).is_some())
                        || ["prefix_path", "prefixPath", "PrefixPath"]
                            .iter()
                            .filter_map(|key| item.get(*key))
                            .any(|v| v.as_str() != Some(prefix_path.as_str()))
                        || item.get("contexts").is_some_and(|v| {
                            !v.as_array().is_some_and(|list| {
                                list.len() <= 16 && list.iter().all(|n| uint32(n).is_some())
                            })
                        })));
            // A missing or malformed version is never an implicit "latest".
            // A declared automatic slot still requires an authenticated package
            // echo, a concrete version and a digest before any CDN request.
            let resolve_latest = widget
                && !conflict
                && md5.is_empty()
                && item.get("plugin_id").and_then(|v| v.as_str()) == Some(provider.as_str())
                && item.get("inner_version").and_then(uint32) == Some(inner_version)
                && item
                    .get("auto_update")
                    .is_some_and(|v| v.as_bool() == Some(true) || uint32(v) == Some(1));
            let version_desc = if widget {
                item.get("version_desc")
                    .and_then(|v| v.as_str())
                    .filter(|v| v.len() <= 32 && v.bytes().all(|b| b.is_ascii_digit() || b == b'.'))
                    .unwrap_or_default()
                    .to_owned()
            } else {
                String::new()
            };
            if game || !out.iter().any(|p: &WxaPluginInfo| p.provider == provider) {
                out.push(WxaPluginInfo {
                    provider,
                    inner_version: if conflict { 0 } else { inner_version },
                    md5,
                    prefix_path,
                    resolve_latest,
                    version_desc,
                });
            }
        }
    }
    out
}

pub(crate) fn apply_attr_kv(meta: &mut MiniProgramMetadata, key: &str, value: &str) {
    match key {
        "AppID" | "Appid" | "AppId" | "WxaAppID" => {
            if !value.is_empty() {
                meta.app_id = value.to_string();
            }
        }
        "NickName" => meta.nickname = value.to_string(),
        "UseModule" => meta.use_module = matches!(value, "1" | "true"),
        "BrandIconURL" | "BigHeadImgUrl" | "SmallHeadImgUrl" => {
            if meta.icon_url.is_empty() && !value.is_empty() {
                meta.icon_url = value.to_string();
            }
        }
        "Signature" => meta.signature = value.to_string(),
        "WxaAppVersionInfo" => {
            if let Ok(json) = serde_json::from_str::<serde_json::Value>(value) {
                meta.modules.clear();
                meta.widgets.clear();
                meta.plugins.clear();
                meta.game_plugin_status.clear();
                meta.game_widget_plugins = Some(game_widget_plugins(&json));
                if let Some(ver) = json
                    .get("AppVersion")
                    .or_else(|| json.get("Version"))
                    .and_then(|v| {
                        v.as_u64()
                            .or_else(|| v.as_str().and_then(|s| s.parse().ok()))
                    })
                {
                    meta.app_version = u32::try_from(ver).unwrap_or(0);
                }
                meta.version_md5 = json
                    .get("VersionMD5")
                    .and_then(|v| v.as_str())
                    .unwrap_or_default()
                    .to_owned();
                meta.without_lib_md5 = json
                    .get("without_lib_md5")
                    .or_else(|| json.get("WithoutLibMd5"))
                    .or_else(|| json.get("withoutLibMd5"))
                    .and_then(|v| v.as_str())
                    .unwrap_or_default()
                    .to_owned();
                meta.has_separated_plugins = json
                    .get("separated_plugin_list")
                    .or_else(|| json.get("separatedPluginList"))
                    .or_else(|| json.get("SeparatedPluginList"))
                    .and_then(|v| v.as_array())
                    .is_some_and(|a| !a.is_empty());
                if let Some(u) = json.get("UseModule") {
                    meta.use_module = json_truthy(u);
                }
                meta.widgets = parse_widgets(&json);
                meta.plugins = parse_plugin_rows(&json, PluginRows::Page);
                let is_mini_game = meta.app_service_type == Some(4);
                let root_widget_plugins = if is_mini_game {
                    Vec::new()
                } else {
                    parse_page_widget_plugins(&json)
                };
                if !root_widget_plugins.is_empty() {
                    meta.has_separated_plugins = true;
                    for pl in root_widget_plugins {
                        merge_plugin_info(&mut meta.plugins, pl);
                    }
                }
                if !is_mini_game {
                    for pl in parse_client_js_ext_plugins(&json) {
                        meta.has_separated_plugins = true;
                        merge_plugin_info(&mut meta.plugins, pl);
                    }
                }
                meta.game_plugin_grants = Some(parse_plugin_rows(&json, PluginRows::Game));
                let list = json
                    .get("module_list")
                    .or_else(|| json.get("NewPackageList"))
                    .or_else(|| json.get("ModuleList"))
                    .and_then(|v| v.as_array());
                if let Some(items) = list {
                    for item in items {
                        let name = item
                            .get("PackageName")
                            .or_else(|| item.get("name"))
                            .and_then(|v| v.as_str())
                            .unwrap_or_default()
                            .to_string();
                        let md5 = item
                            .get("PackageMD5")
                            .or_else(|| item.get("md5"))
                            .and_then(|v| v.as_str())
                            .unwrap_or_default()
                            .to_string();
                        let without_lib_md5 = item
                            .get("without_lib_md5")
                            .or_else(|| item.get("WithoutLibMd5"))
                            .or_else(|| item.get("withoutLibMd5"))
                            .and_then(|v| v.as_str())
                            .unwrap_or_default()
                            .to_string();
                        let mod_widget_plugins = if is_mini_game {
                            Vec::new()
                        } else {
                            parse_page_widget_plugins(item)
                        };
                        let has_separated_plugins = item
                            .get("separated_plugin_list")
                            .or_else(|| item.get("separatedPluginList"))
                            .or_else(|| item.get("SeparatedPluginList"))
                            .and_then(|v| v.as_array())
                            .is_some_and(|a| !a.is_empty())
                            || !mod_widget_plugins.is_empty();
                        let independent = item
                            .get("Independent")
                            .or_else(|| item.get("independent"))
                            .and_then(|v| v.as_bool())
                            .unwrap_or(false);
                        let widgets = parse_widgets(item);
                        if name.is_empty() || name == "__APP__" {
                            if let Some(grants) = &mut meta.game_plugin_grants {
                                grants.extend(parse_plugin_rows(item, PluginRows::Game));
                            }
                            if let Some(grants) = &mut meta.game_widget_plugins {
                                grants.extend(game_widget_plugins(item));
                            }
                        }
                        for pl in parse_plugin_rows(item, PluginRows::Page)
                            .into_iter()
                            .chain(mod_widget_plugins)
                            .chain(if is_mini_game {
                                Vec::new()
                            } else {
                                parse_client_js_ext_plugins(item)
                            })
                        {
                            merge_plugin_info(&mut meta.plugins, pl);
                        }
                        if !md5.is_empty() || !without_lib_md5.is_empty() || !widgets.is_empty() {
                            meta.modules.push(WxaModuleInfo {
                                name,
                                md5,
                                without_lib_md5,
                                has_separated_plugins,
                                independent,
                                widgets,
                            });
                        }
                    }
                }
            }
        }
        "WxaAppInfo" => {
            if let Ok(json) = serde_json::from_str::<serde_json::Value>(value) {
                let mut services = ["AppServiceType", "app_service_type", "appServiceType"]
                    .iter()
                    .filter_map(|key| json.get(*key));
                if let Some(service) = services.next() {
                    let value = uint32(service);
                    meta.app_service_type = Some(
                        value
                            .filter(|_| services.all(|v| uint32(v) == value))
                            .unwrap_or(0),
                    );
                }
                if let Some(aid) = json
                    .get("Appid")
                    .or_else(|| json.get("AppID"))
                    .or_else(|| json.get("AppId"))
                    .or_else(|| json.get("appid"))
                    .and_then(|v| v.as_str())
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                {
                    meta.app_id = aid.to_string();
                }
                // Some payloads flatten Network; incremental updates must preserve
                // omitted lists, but a supplied empty list explicitly revokes access.
                for (key, target) in [
                    ("RequestDomain", &mut meta.request_domains),
                    ("WsRequestDomain", &mut meta.ws_request_domains),
                    ("UploadDomain", &mut meta.upload_domains),
                    ("DownloadDomain", &mut meta.download_domains),
                    ("BizDomain", &mut meta.biz_domains),
                    ("TcpDomain", &mut meta.tcp_domains),
                    ("UdpDomain", &mut meta.udp_domains),
                ] {
                    if let Some(value) = json
                        .get("Network")
                        .and_then(|net| net.get(key))
                        .or_else(|| json.get(key))
                    {
                        *target = value
                            .as_array()
                            .into_iter()
                            .flatten()
                            .filter_map(|entry| entry.as_str())
                            .map(str::trim)
                            .filter(|entry| !entry.is_empty())
                            .map(str::to_owned)
                            .collect();
                    }
                }
            }
        }
        "StablePassThroughInfo" => {
            let trimmed = value.trim();
            if trimmed.is_empty() {
                return;
            }
            if trimmed.len() <= 64 * 1024 {
                meta.stable_pass_through_info_json = Some(trimmed.to_string());
            }
            if let Ok(json) = serde_json::from_str::<serde_json::Value>(trimmed) {
                if let Some(list) = json
                    .get("wxa_open_url_domain_list")
                    .or_else(|| json.pointer("/stablePassThroughInfo/wxa_open_url_domain_list"))
                    .and_then(|v| v.as_array())
                {
                    let mut domains = Vec::new();
                    for entry in list {
                        if let Some(raw) = entry.as_str() {
                            let host = raw.trim();
                            if !host.is_empty()
                                && !domains
                                    .iter()
                                    .any(|existing: &String| existing.eq_ignore_ascii_case(host))
                            {
                                domains.push(host.to_string());
                            }
                        }
                    }
                    meta.open_url_domains = domains;
                }
            }
        }
        _ => {}
    }
}

/// Encode `LaunchWxaAppRequest` (CGI 1122).
pub fn encode_launch_wxa_app_request(
    account: &AccountState,
    app_id: &str,
    version_type: u32,
    app_version: u32,
    scene: u32,
    page_path: Option<&str>,
) -> Result<Vec<u8>> {
    let base = wire::base_request(&account.device, account.uin, 0)?;
    let mut base_info_parts = vec![
        p::uint(1, u64::from(version_type)),
        p::uint(2, u64::from(app_version)),
        p::uint(3, u64::from(scene)),
    ];
    if let Some(path) = page_path.filter(|s| !s.is_empty()) {
        base_info_parts.push(p::bytes(4, path.as_bytes()));
    }
    base_info_parts.push(p::uint(5, 0));
    base_info_parts.push(p::uint(6, 0));
    let base_info = p::message(&base_info_parts)?;
    let pub_lib = p::message(&[p::uint(1, 0), p::uint(2, 0), p::uint(3, 0)])?;
    let src = p::message(&[p::uint(1, u64::from(scene)), p::uint(2, 0)])?;

    p::message(&[
        p::bytes(1, &base),
        p::bytes(2, app_id.as_bytes()),
        p::bytes(3, &base_info),
        p::uint(4, 1),
        p::bytes(6, &pub_lib),
        p::bytes(18, &src),
    ])
}

pub fn decode_launch_wxa_app_response(raw: &[u8]) -> Result<LaunchActionResult> {
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "wxa_reply_too_large");
    let fields = p::decode(raw)?;
    ExtensionServiceRejected::check(ExtensionService::MiniProgram, p::base_code(&fields)?)?;

    let mut out = LaunchActionResult::default();
    if let Some(action_raw) = p::optional_data(&fields, 2)? {
        let action = p::decode(action_raw)?;
        out.action_code = opt_u64(&action, 1)?.unwrap_or(0) as u32;
        out.open_url = opt_str(&action, 2)?.unwrap_or_default();
        out.alert_msg = opt_str(&action, 4)?.unwrap_or_default();
        out.alert_title = opt_str(&action, 5)?.unwrap_or_default();
    }
    out.open_id = opt_str(&fields, 8)?.unwrap_or_default();
    Ok(out)
}

/// One package to request from `BatchGetDownloadUrl` (CGI 1713).
#[derive(Debug, Clone)]
pub struct DownloadUrlReqSpec {
    pub app_id: String,
    pub module_name: Option<String>,
    pub app_version: u32,
    pub package_type: u32,
    pub version_type: u32,
    pub need_latest_version: bool,
    pub supported_encrypt_version: Option<u32>,
    /// `RequestPackageInfo` field 2 (Mini Program username, optional).
    pub username: Option<String>,
    /// `GetDownloadUrlReqItem` field 6 (`need_zstd`).
    pub need_zstd: bool,
    /// `GetDownloadUrlReqItem` field 7 (account uin).
    pub include_uin: bool,
    /// Use the account's real session key in `BaseRequest` field 1.
    pub use_real_session_key: bool,
}

/// Mac WeChat 4.2.1.9 client version (`0xf2642109`, verified in `wechat.arm64.dylib` `0x2197fc`).
pub const WXA_MAC_CLIENT_VERSION: i32 = -228_318_967;
/// Device type string used by Mac WeChat for Mini Program CGIs.
pub const WXA_MAC_DEVICE_TYPE: &str = "UnifiedPCMac";
/// iOS WeChat client version (`0x18003630`).
pub const WXA_IOS_CLIENT_VERSION: i32 = 0x1800_3630;
/// Android WeChat client version (`0x28003637`).
pub const WXA_ANDROID_CLIENT_VERSION: i32 = 0x2800_3637;
/// WeChatAppEx iMac plugin client version (`0x100066dd`, verified in `WeChatAppEx` `0x63e83e8`).
pub const WXA_IMAC_PLUGIN_CLIENT_VERSION: i32 = 0x1000_66dd;

/// Source of `BaseRequest.SessionKey` in `BatchGetDownloadUrlRequest`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum SessionKeyMode {
    #[default]
    Zero,
    Literal,
    Account,
}

/// Client identity and outer envelope options for `BatchGetDownloadUrl` (CGI 1713).
#[derive(Debug, Clone, Default)]
pub struct DownloadRequestProfile {
    pub client_version: Option<i32>,
    pub device_type: Option<String>,
    pub session_key_mode: SessionKeyMode,
    pub outer_client_version: Option<u32>,
    pub outer_scene: Option<u32>,
    pub request_source_scene: Option<u32>,
}

fn encode_comm_request_source(scene: u32) -> Result<Vec<u8>> {
    p::message(&[
        p::uint(1, u64::from(scene)),
        p::uint(2, 0),
        p::uint(3, 1),
        p::uint(4, 0),
    ])
}

/// Integrated package types whose `module_name` is omitted in download URL requests.
pub(crate) fn is_integrated_package_type(package_type: u32) -> bool {
    matches!(package_type, 0 | 12 | 22)
}

fn wxa_base_request(account: &AccountState, profile: &DownloadRequestProfile) -> Result<Vec<u8>> {
    let session_key: &[u8] = match profile.session_key_mode {
        SessionKeyMode::Zero => &[0],
        SessionKeyMode::Literal => b"sessionkey",
        SessionKeyMode::Account if !account.session_key.is_empty() => &account.session_key,
        SessionKeyMode::Account => &[0],
    };
    let client_version = profile
        .client_version
        .unwrap_or(account.device.client_version);
    let device_type = profile
        .device_type
        .as_deref()
        .unwrap_or(&account.device.device_type);
    p::message(&[
        p::bytes(1, session_key),
        p::uint(2, u64::from(account.uin)),
        p::bytes(3, &account.device.device_id),
        p::int32(4, client_version),
        p::bytes(5, device_type.as_bytes()),
        p::uint(6, 0),
    ])
}

/// Encode `BatchGetDownloadUrlRequest` (CGI 1713) with an explicit client profile.
pub fn encode_batch_get_download_url_requests_with_profile(
    account: &AccountState,
    specs: &[DownloadUrlReqSpec],
    profile: &DownloadRequestProfile,
) -> Result<Vec<u8>> {
    ensure!(!specs.is_empty(), "no package requested");
    let base = wxa_base_request(account, profile)?;
    let mut parts = vec![p::bytes(1, &base)];
    for spec in specs {
        let mut pkg = vec![p::bytes(1, spec.app_id.as_bytes())];
        if let Some(u) = spec.username.as_deref().filter(|s| !s.is_empty()) {
            pkg.push(p::bytes(2, u.as_bytes()));
        }
        if let Some(m) = spec
            .module_name
            .as_deref()
            .filter(|s| !s.is_empty() && !is_integrated_package_type(spec.package_type))
        {
            pkg.push(p::bytes(3, m.as_bytes()));
        }
        pkg.push(p::uint(4, u64::from(spec.package_type)));
        pkg.push(p::uint(5, u64::from(spec.version_type)));
        let req_pkg = p::message(&pkg)?;
        let mut item_parts = vec![p::bytes(1, &req_pkg)];
        if let Some(enc) = spec.supported_encrypt_version {
            item_parts.push(p::uint(3, u64::from(enc)));
        }
        item_parts.push(p::uint(4, u64::from(spec.app_version)));
        item_parts.push(p::uint(
            5,
            u64::from(spec.need_latest_version || spec.app_version == 0),
        ));
        if spec.need_zstd {
            item_parts.push(p::uint(6, 1));
        }
        if spec.include_uin {
            item_parts.push(p::uint(7, u64::from(account.uin)));
        }
        let item = p::message(&item_parts)?;
        parts.push(p::bytes(2, &item));
    }
    if let Some(scene) = profile.outer_scene {
        parts.push(p::uint(3, u64::from(scene)));
    }
    if let Some(scene) = profile.request_source_scene {
        let src = encode_comm_request_source(scene)?;
        parts.push(p::bytes(4, &src));
    }
    p::message(&parts)
}

/// Encode `BatchGetDownloadUrlRequest` (CGI 1713) using the Mac `WeChatAppEx` profile.
pub fn encode_batch_get_download_url_requests(
    account: &AccountState,
    specs: &[DownloadUrlReqSpec],
    _scene: u32,
) -> Result<Vec<u8>> {
    let profile = DownloadRequestProfile {
        client_version: Some(WXA_MAC_CLIENT_VERSION),
        device_type: Some(WXA_MAC_DEVICE_TYPE.to_string()),
        session_key_mode: if specs.iter().any(|s| s.use_real_session_key) {
            SessionKeyMode::Account
        } else {
            SessionKeyMode::Literal
        },
        outer_client_version: None,
        outer_scene: None,
        request_source_scene: None,
    };
    encode_batch_get_download_url_requests_with_profile(account, specs, &profile)
}

pub fn decode_batch_get_download_url_response(raw: &[u8]) -> Result<Vec<DownloadUrlItem>> {
    fn number(fields: &[p::Field], id: u32) -> Result<Option<u64>> {
        match p::optional(fields, id)? {
            Some(p::Value::Varint(n)) => Ok(Some(*n)),
            None => Ok(None),
            _ => anyhow::bail!("invalid download metadata"),
        }
    }
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "wxa_reply_too_large");
    let fields = p::decode(raw)?;
    ExtensionServiceRejected::check(ExtensionService::MiniProgram, p::base_code(&fields)?)?;

    let mut items = Vec::new();
    for field in fields.iter().filter(|f| f.number == 2) {
        if let p::Value::Bytes(item_raw) = &field.value {
            let f = p::decode(item_raw)?;
            // GetDownloadUrlRespItem is NOT the request layout. The 4.2.1
            // serializer maps tag 0x28 (field 5) to the value consumed as
            // DownloadUrlInfo.version. Field 4 is independent, never a pin.
            let _ = u32::try_from(number(&f, 4)?.unwrap_or(0))?;
            let mut item = DownloadUrlItem {
                errcode: number(&f, 1)?.unwrap_or(0) as i64,
                url: opt_str(&f, 2)?.unwrap_or_default(),
                md5: opt_str(&f, 3)?.unwrap_or_default(),
                app_version: u32::try_from(number(&f, 5)?.unwrap_or(0))?,
                is_patch: number(&f, 6)?.unwrap_or(0) != 0,
                is_zstd: number(&f, 7)?.unwrap_or(0) != 0,
                ..Default::default()
            };
            if let Some(pkg_raw) = p::optional_data(&f, 20)? {
                let pf = p::decode(pkg_raw)?;
                item.module_name = opt_str(&pf, 3)?.unwrap_or_default();
                item.package_type = u32::try_from(number(&pf, 4)?.unwrap_or(0))?;
                item.package_app_id = opt_str(&pf, 1)?.unwrap_or_default();
                item.package_version_type = number(&pf, 5)?.map(u32::try_from).transpose()?;
            }
            item.extra_fields = f
                .iter()
                .filter(|x| !matches!(x.number, 1..=7 | 20))
                .map(|x| match &x.value {
                    p::Value::Varint(v) => format!("{}={}", x.number, v),
                    p::Value::Bytes(b) => format!("{}=<{}B>", x.number, b.len()),
                    _ => format!("{}=?", x.number),
                })
                .collect::<Vec<_>>()
                .join(",");
            items.push(item);
        }
    }
    Ok(items)
}

/// Request specification for `GetWxaAppCDNDownloadUrl` (CGI 1139).
#[derive(Debug, Clone)]
pub struct CdnDownloadUrlReqSpec {
    pub app_id: String,
    pub app_version: u32,
    pub version_md5: Option<String>,
    pub package_type: u32,
    pub module_name: Option<String>,
    pub scene: u32,
}

/// Decoded response from `GetWxaAppCDNDownloadUrl` (CGI 1139).
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct CdnDownloadUrlResult {
    pub ret: i64,
    pub url: String,
    pub lifespan: u32,
    pub patch_url: String,
    pub zstd_url: String,
}

/// Encode `GetWxaAppCDNDownloadUrlRequest` (CGI 1139).
pub fn encode_get_wxa_cdn_download_url_request(
    account: &AccountState,
    spec: &CdnDownloadUrlReqSpec,
) -> Result<Vec<u8>> {
    let base = wire::base_request(&account.device, account.uin, 0)?;
    let src = encode_comm_request_source(spec.scene)?;
    let mut parts = vec![
        p::bytes(1, &base),
        p::uint(2, 0),
        p::bytes(3, spec.app_id.as_bytes()),
        p::uint(4, u64::from(spec.app_version)),
    ];
    if let Some(md5) = spec.version_md5.as_deref().filter(|s| !s.is_empty()) {
        parts.push(p::bytes(5, md5.as_bytes()));
    }
    parts.push(p::uint(6, u64::from(spec.package_type)));
    parts.push(p::uint(7, 0));
    if let Some(m) = spec
        .module_name
        .as_deref()
        .filter(|s| !s.is_empty() && !is_integrated_package_type(spec.package_type))
    {
        parts.push(p::bytes(8, m.as_bytes()));
    }
    parts.push(p::uint(9, 0));
    parts.push(p::uint(18, u64::from(spec.scene)));
    parts.push(p::bytes(19, &src));
    p::message(&parts)
}

/// Decode `GetWxaAppCDNDownloadUrlResponse` (CGI 1139).
pub fn decode_get_wxa_cdn_download_url_response(raw: &[u8]) -> Result<CdnDownloadUrlResult> {
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "wxa_reply_too_large");
    let fields = p::decode(raw)?;
    ExtensionServiceRejected::check(ExtensionService::MiniProgram, p::base_code(&fields)?)?;
    Ok(CdnDownloadUrlResult {
        ret: opt_u64(&fields, 2)?.unwrap_or(0) as i64,
        url: opt_str(&fields, 3)?.unwrap_or_default(),
        lifespan: opt_u64(&fields, 4)?.unwrap_or(0) as u32,
        patch_url: opt_str(&fields, 5)?.unwrap_or_default(),
        zstd_url: opt_str(&fields, 8)?.unwrap_or_default(),
    })
}

fn encode_wxa_external_info(scene: u32) -> Result<Vec<u8>> {
    p::message(&[p::uint(2, u64::from(scene)), p::uint(3, 1)])
}

fn decode_jsapi_base_response(raw: &[u8]) -> Result<(i64, String)> {
    let f = p::decode(raw)?;
    Ok((
        opt_u64(&f, 1)?.unwrap_or(0) as i64,
        opt_str(&f, 2)?.unwrap_or_default(),
    ))
}

pub fn encode_js_login_request(
    account: &AccountState,
    app_id: &str,
    scopes: &[String],
    version_type: u32,
    scene: u32,
) -> Result<Vec<u8>> {
    let base = wire::base_request(&account.device, account.uin, 0)?;
    let ext = encode_wxa_external_info(scene)?;
    let mut parts = vec![p::bytes(1, &base), p::bytes(2, app_id.as_bytes())];
    for s in scopes {
        parts.push(p::bytes(3, s.as_bytes()));
    }
    parts.push(p::uint(4, 1));
    parts.push(p::uint(7, u64::from(version_type)));
    parts.push(p::bytes(8, &ext));
    p::message(&parts)
}

pub fn decode_js_login_response(raw: &[u8]) -> Result<JsLoginResult> {
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "wxa_reply_too_large");
    let fields = p::decode(raw)?;
    ExtensionServiceRejected::check(ExtensionService::MiniProgram, p::base_code(&fields)?)?;
    let mut out = JsLoginResult::default();
    if let Some(js_raw) = p::optional_data(&fields, 2)? {
        let (c, m) = decode_jsapi_base_response(js_raw)?;
        out.errcode = c;
        out.errmsg = m;
    }
    out.code = opt_str(&fields, 3)?.unwrap_or_default();
    out.app_name = opt_str(&fields, 5)?.unwrap_or_default();
    out.app_icon_url = opt_str(&fields, 6)?.unwrap_or_default();
    out.open_id = opt_str(&fields, 7)?.unwrap_or_default();
    Ok(out)
}

pub fn encode_js_operate_wx_data_request(
    account: &AccountState,
    app_id: &str,
    data: &[u8],
    grant_scope: Option<&str>,
    version_type: u32,
    scene: u32,
) -> Result<Vec<u8>> {
    let base = wire::base_request(&account.device, account.uin, 0)?;
    let ext = encode_wxa_external_info(scene)?;
    let scope = grant_scope.filter(|s| !s.is_empty());
    let opt: u64 = if scope.is_some() { 1 } else { 0 };
    let mut parts = vec![
        p::bytes(1, &base),
        p::bytes(2, app_id.as_bytes()),
        p::bytes(3, data),
    ];
    if let Some(s) = scope {
        parts.push(p::bytes(4, s.as_bytes()));
    }
    parts.push(p::uint(5, opt));
    parts.push(p::uint(6, u64::from(version_type)));
    parts.push(p::bytes(7, &ext));
    p::message(&parts)
}

/// Encode `JSOperateWxDataRequest` for `CGI 1141` (`/cgi-bin/mmbiz-bin/js-getuserwxphone`).
///
/// Verified in `WeChatAppEx Framework` (`0x574fa94..0x575001c`, `0x6394dcc..0x6394f30`):
/// `js-getuserwxphone` populates ONLY `base_request` (1), `app_id` (2), and `data` (3),
/// omitting `grant_scope` (4), `opt` (5), `version_type` (6), and `ext` (7).
pub fn encode_js_get_user_wx_phone_request(
    account: &AccountState,
    app_id: &str,
    data: &[u8],
) -> Result<Vec<u8>> {
    let base = wire::base_request(&account.device, account.uin, 0)?;
    p::message(&[
        p::bytes(1, &base),
        p::bytes(2, app_id.as_bytes()),
        p::bytes(3, data),
    ])
}

/// Encode `JSOperateWxDataRequest` for `CGI 1141` using an explicit [`DownloadRequestProfile`].
pub fn encode_js_get_user_wx_phone_request_with_profile(
    account: &AccountState,
    app_id: &str,
    data: &[u8],
    profile: &DownloadRequestProfile,
) -> Result<Vec<u8>> {
    let base = wxa_base_request(account, profile)?;
    p::message(&[
        p::bytes(1, &base),
        p::bytes(2, app_id.as_bytes()),
        p::bytes(3, data),
    ])
}

pub fn decode_js_operate_wx_data_response(raw: &[u8]) -> Result<JsOperateWxDataResult> {
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "wxa_reply_too_large");
    let fields = p::decode(raw)?;
    ExtensionServiceRejected::check(ExtensionService::MiniProgram, p::base_code(&fields)?)?;
    let mut out = JsOperateWxDataResult::default();
    if let Some(js_raw) = p::optional_data(&fields, 2)? {
        let (c, m) = decode_jsapi_base_response(js_raw)?;
        out.errcode = c;
        out.errmsg = m;
    }
    out.data_utf8 = opt_str(&fields, 3)?.unwrap_or_default();
    if let Some(scope_raw) = p::optional_data(&fields, 4)? {
        let sf = p::decode(scope_raw)?;
        out.scope = opt_str(&sf, 1)?.unwrap_or_default();
        out.scope_desc = opt_str(&sf, 2)?.unwrap_or_default();
    }
    out.app_name = opt_str(&fields, 5)?.unwrap_or_default();
    out.app_icon_url = opt_str(&fields, 6)?.unwrap_or_default();
    Ok(out)
}

/// Encode `WxaAppGetAuthInfoReq` (CGI 1115).
pub fn encode_wxa_get_auth_info_request(
    account: &AccountState,
    app_id: &str,
    username: Option<&str>,
) -> Result<Vec<u8>> {
    let base = wire::base_request(&account.device, account.uin, 0)?;
    let mut parts = vec![p::bytes(1, &base), p::bytes(2, app_id.as_bytes())];
    if let Some(u) = username.filter(|s| !s.is_empty()) {
        parts.push(p::bytes(3, u.as_bytes()));
    }
    p::message(&parts)
}

fn decode_wxa_auth_item(raw: &[u8]) -> Result<WxaAuthItem> {
    let f = p::decode(raw)?;
    Ok(WxaAuthItem {
        scope: opt_str(&f, 1)?.unwrap_or_default(),
        scope_desc: opt_str(&f, 2)?.unwrap_or_default(),
        state: opt_u64(&f, 3)?.unwrap_or(0) as u32,
    })
}

/// Decode `WxaAppGetAuthInfoResp` (CGI 1115).
pub fn decode_wxa_get_auth_info_response(raw: &[u8]) -> Result<WxaGetAuthInfoResult> {
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "wxa_reply_too_large");
    let fields = p::decode(raw)?;
    ExtensionServiceRejected::check(ExtensionService::MiniProgram, p::base_code(&fields)?)?;
    let mut out = WxaGetAuthInfoResult::default();
    if let Some(js_raw) = p::optional_data(&fields, 2)? {
        let (c, m) = decode_jsapi_base_response(js_raw)?;
        out.errcode = c;
        out.errmsg = m;
    }
    for field in fields.iter().filter(|f| f.number == 3) {
        if let p::Value::Bytes(raw_item) = &field.value {
            out.items.push(decode_wxa_auth_item(raw_item)?);
        }
    }
    Ok(out)
}

/// Encode `JSRefreshSessionRequest` (CGI 1196).
pub fn encode_js_refresh_session_request(
    account: &AccountState,
    app_id: &str,
    version_type: u32,
    scene: u32,
) -> Result<Vec<u8>> {
    let base = wire::base_request(&account.device, account.uin, 0)?;
    let ext = encode_wxa_external_info(scene)?;
    p::message(&[
        p::bytes(1, &base),
        p::bytes(2, app_id.as_bytes()),
        p::uint(3, u64::from(version_type)),
        p::bytes(4, &ext),
    ])
}

/// Decode `JSRefreshSessionResponse` (CGI 1196).
pub fn decode_js_refresh_session_response(raw: &[u8]) -> Result<JsRefreshSessionResult> {
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "wxa_reply_too_large");
    let fields = p::decode(raw)?;
    ExtensionServiceRejected::check(ExtensionService::MiniProgram, p::base_code(&fields)?)?;
    let mut out = JsRefreshSessionResult::default();
    if let Some(js_raw) = p::optional_data(&fields, 2)? {
        let (c, m) = decode_jsapi_base_response(js_raw)?;
        out.errcode = c;
        out.errmsg = m;
    }
    out.session_expire_in = opt_u64(&fields, 3)?.unwrap_or(0) as u32;
    Ok(out)
}

/// Encode `JSAuthorizeRequest` (CGI 1157).
pub fn encode_js_authorize_request(
    account: &AccountState,
    app_id: &str,
    scopes: &[String],
    version_type: u32,
    scene: u32,
) -> Result<Vec<u8>> {
    let base = wire::base_request(&account.device, account.uin, 0)?;
    let ext = encode_wxa_external_info(scene)?;
    let mut parts = vec![p::bytes(1, &base), p::bytes(2, app_id.as_bytes())];
    for s in scopes {
        parts.push(p::bytes(3, s.as_bytes()));
    }
    parts.push(p::uint(4, u64::from(version_type)));
    parts.push(p::bytes(5, &ext));
    p::message(&parts)
}

/// Decode `JSAuthorizeResponse` (CGI 1157).
pub fn decode_js_authorize_response(raw: &[u8]) -> Result<JsAuthorizeResult> {
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "wxa_reply_too_large");
    let fields = p::decode(raw)?;
    ExtensionServiceRejected::check(ExtensionService::MiniProgram, p::base_code(&fields)?)?;
    let mut out = JsAuthorizeResult::default();
    if let Some(js_raw) = p::optional_data(&fields, 2)? {
        let (c, m) = decode_jsapi_base_response(js_raw)?;
        out.errcode = c;
        out.errmsg = m;
    }
    for field in fields.iter().filter(|f| f.number == 3) {
        if let p::Value::Bytes(raw_scope) = &field.value {
            out.scopes.push(decode_wxa_auth_item(raw_scope)?);
        }
    }
    out.app_name = opt_str(&fields, 4)?.unwrap_or_default();
    out.app_icon_url = opt_str(&fields, 5)?.unwrap_or_default();
    Ok(out)
}

/// Encode `JSAuthorizeConfirmRequest` (CGI 1158). `opt`: `1` = allow, `2` = deny.
pub fn encode_js_authorize_confirm_request(
    account: &AccountState,
    app_id: &str,
    scopes: &[String],
    opt: u32,
    version_type: u32,
    scene: u32,
) -> Result<Vec<u8>> {
    let base = wire::base_request(&account.device, account.uin, 0)?;
    let ext = encode_wxa_external_info(scene)?;
    let mut parts = vec![p::bytes(1, &base), p::bytes(2, app_id.as_bytes())];
    for s in scopes {
        parts.push(p::bytes(3, s.as_bytes()));
    }
    parts.push(p::uint(4, u64::from(opt)));
    parts.push(p::uint(5, u64::from(version_type)));
    parts.push(p::bytes(6, &ext));
    p::message(&parts)
}

/// Decode `JSAuthorizeConfirmResponse` (CGI 1158).
pub fn decode_js_authorize_confirm_response(raw: &[u8]) -> Result<(i64, String)> {
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "wxa_reply_too_large");
    let fields = p::decode(raw)?;
    ExtensionServiceRejected::check(ExtensionService::MiniProgram, p::base_code(&fields)?)?;
    if let Some(js_raw) = p::optional_data(&fields, 2)? {
        return decode_jsapi_base_response(js_raw);
    }
    Ok((0, String::new()))
}

/// Mask a phone number for authorization display (e.g. `176****1056`).
pub fn mask_mobile_number(mobile: &str) -> String {
    let trimmed = mobile.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    let digits: Vec<char> = trimmed.chars().collect();
    if digits.len() == 11 && digits.iter().all(|c| c.is_ascii_digit()) {
        let prefix: String = digits[..3].iter().collect();
        let suffix: String = digits[7..].iter().collect();
        return format!("{prefix}****{suffix}");
    }
    if digits.len() >= 7 && digits.iter().all(|c| c.is_ascii_digit()) {
        let mid_start = (digits.len() - 4) / 2;
        let prefix: String = digits[..mid_start].iter().collect();
        let suffix: String = digits[mid_start + 4..].iter().collect();
        return format!("{prefix}****{suffix}");
    }
    trimmed.to_string()
}

pub fn encode_get_wxa_usage_record_request(
    account: &AccountState,
    history_count: u32,
) -> Result<Vec<u8>> {
    let base = wire::base_request(&account.device, account.uin, 0)?;
    p::message(&[
        p::bytes(1, &base),
        p::uint(2, 0),
        p::uint(3, 0),
        p::uint(4, u64::from(history_count)),
        p::uint(5, 0),
    ])
}

fn decode_wxa_app_item(raw: &[u8]) -> Result<WxaUsageRecordItem> {
    let f = p::decode(raw)?;
    let raw_f6 = opt_str(&f, 6)?.unwrap_or_default();
    let app_id = if raw_f6.starts_with("wx") && raw_f6.bytes().all(|b| b.is_ascii_alphanumeric()) {
        raw_f6
    } else {
        String::new()
    };
    Ok(WxaUsageRecordItem {
        username: opt_str(&f, 1)?.unwrap_or_default(),
        update_time: opt_u64(&f, 2)?.unwrap_or(0) as u32,
        version_type: opt_u64(&f, 3)?.unwrap_or(0) as u32,
        is_star: opt_u64(&f, 5)?.unwrap_or(0) != 0,
        app_id,
        app_version: opt_u64(&f, 7)?.unwrap_or(0) as u32,
        ..Default::default()
    })
}

pub fn decode_get_wxa_usage_record_response(raw: &[u8]) -> Result<WxaUsageRecordList> {
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "wxa_reply_too_large");
    let fields = p::decode(raw)?;
    ExtensionServiceRejected::check(ExtensionService::MiniProgram, p::base_code(&fields)?)?;
    let mut out = WxaUsageRecordList::default();
    if let Some(js_raw) = p::optional_data(&fields, 2)? {
        let (c, m) = decode_jsapi_base_response(js_raw)?;
        out.errcode = c;
        out.errmsg = m;
    }
    for field in fields.iter().filter(|f| f.number == 3) {
        if let p::Value::Bytes(raw_item) = &field.value {
            out.starred.push(decode_wxa_app_item(raw_item)?);
        }
    }
    for field in fields.iter().filter(|f| f.number == 4) {
        if let p::Value::Bytes(raw_item) = &field.value {
            let item = decode_wxa_app_item(raw_item)?;
            if let Some(existing) = out.recent.iter_mut().find(|r| {
                r.version_type == item.version_type
                    && ((!item.username.is_empty() && r.username == item.username)
                        || (!item.app_id.is_empty() && r.app_id == item.app_id))
            }) {
                if item.update_time >= existing.update_time {
                    existing.update_time = item.update_time;
                }
                if existing.app_id.is_empty() && !item.app_id.is_empty() {
                    existing.app_id = item.app_id;
                }
                if existing.username.is_empty() && !item.username.is_empty() {
                    existing.username = item.username;
                }
                if item.app_version > existing.app_version {
                    existing.app_version = item.app_version;
                }
                existing.is_star = existing.is_star || item.is_star;
            } else {
                out.recent.push(item);
            }
        }
    }
    // Native WeChat sorts recent Mini Programs by update_time descending.
    out.recent.sort_by(|a, b| b.update_time.cmp(&a.update_time));
    Ok(out)
}

/// Async RPC helpers backed by `ExtensionRpcSession`.
pub async fn rpc_wxa_attr_sync(
    rpc: &ExtensionRpcSession,
    username: Option<&str>,
    app_id: Option<&str>,
    scene: u32,
) -> Result<MiniProgramMetadata> {
    rpc_wxa_attr_sync_incremental(rpc, username, app_id, scene, None).await
}

pub async fn rpc_wxa_attr_sync_incremental(
    rpc: &ExtensionRpcSession,
    username: Option<&str>,
    app_id: Option<&str>,
    scene: u32,
    base: Option<&MiniProgramMetadata>,
) -> Result<MiniProgramMetadata> {
    use base64::{engine::general_purpose::STANDARD, Engine as _};

    let user = username.map(str::to_owned);
    let aid = app_id.map(str::to_owned);
    // A delta may omit unchanged network grants even when the package
    // version is current. Only a full response can repair this cache.
    let base_owned = base
        .filter(|m| !m.needs_network_sync())
        .filter(|m| {
            aid.as_deref()
                .is_none_or(|id| id.is_empty() || id == m.app_id)
        })
        .cloned();
    let last_ver = base_owned
        .as_ref()
        .filter(|m| !m.app_id.is_empty() && m.app_version > 0)
        .and_then(|m| m.last_attr_version_b64.as_deref())
        .and_then(|b64| STANDARD.decode(b64).ok());
    let req_user = user.clone();
    let req_aid = aid.clone();
    rpc.call_cgi_guarded(
        move |state| {
            let body = encode_wxa_attr_sync_request_with_version(
                state,
                req_user.as_deref(),
                req_aid.as_deref(),
                scene,
                last_ver.as_deref(),
            )?;
            Ok((CGI_WXA_ATTR_SYNC, Cow::Borrowed(PATH_WXA_ATTR_SYNC), body))
        },
        move |_state, reply| {
            let mut meta = decode_wxa_attr_sync_response_merging(reply, base_owned.as_ref())?;
            if let Some(expected) = aid.as_deref().filter(|s| !s.is_empty()) {
                ensure!(
                    meta.app_id.is_empty() || meta.app_id == expected,
                    "attr identity mismatch"
                );
            }
            if meta.username.is_empty() {
                if let Some(ref u) = user {
                    meta.username = u.clone();
                }
            }
            if meta.app_id.is_empty() {
                if let Some(ref a) = aid {
                    meta.app_id = a.clone();
                }
            }
            Ok(meta)
        },
        || Ok(()),
    )
    .await
    .context("wxaattrsync RPC failed")
}

pub async fn rpc_launch_wxa_app(
    rpc: &ExtensionRpcSession,
    app_id: &str,
    version_type: u32,
    app_version: u32,
    scene: u32,
    page_path: Option<&str>,
) -> Result<LaunchActionResult> {
    let aid = app_id.to_owned();
    let path = page_path.map(str::to_owned);
    rpc.call_cgi_guarded(
        move |state| {
            let body = encode_launch_wxa_app_request(
                state,
                &aid,
                version_type,
                app_version,
                scene,
                path.as_deref(),
            )?;
            Ok((CGI_LAUNCH_WXA_APP, Cow::Borrowed(PATH_LAUNCH_WXA_APP), body))
        },
        |_state, reply| decode_launch_wxa_app_response(reply),
        || Ok(()),
    )
    .await
    .context("launchwxaapp RPC failed")
}

#[derive(Debug, Clone, Serialize, Deserialize, Default, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct LaunchBusinessWxaappResult {
    pub app_id: String,
    pub path_and_query: String,
    pub path: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub lite_app_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub lite_app_page: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub lite_app_query: Option<String>,
    pub errcode: i32,
    pub errmsg: String,
}

/// Encode `LaunchBusinessWxaappRequest` (CGI 1268).
pub fn encode_launch_business_wxaapp_request(
    base_req: &[u8],
    business_type: &str,
    query: &str,
    referrer_appid: &str,
    referrer_url: &str,
    source: u32,
) -> Result<Vec<u8>> {
    let mut parts = vec![
        p::bytes(1, base_req),
        p::bytes(2, business_type.as_bytes()),
    ];
    if !query.is_empty() {
        parts.push(p::bytes(3, query.as_bytes()));
    }
    if !referrer_appid.is_empty() {
        parts.push(p::bytes(4, referrer_appid.as_bytes()));
    }
    if !referrer_url.is_empty() {
        parts.push(p::bytes(5, referrer_url.as_bytes()));
    }
    parts.push(p::uint(6, u64::from(source)));
    p::message(&parts)
}

/// Decode `LaunchBusinessWxaappResponse` (CGI 1268).
pub fn decode_launch_business_wxaapp_response(raw: &[u8]) -> Result<LaunchBusinessWxaappResult> {
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "wxa_reply_too_large");
    let fields = p::decode(raw)?;
    ExtensionServiceRejected::check(ExtensionService::MiniProgram, p::base_code(&fields)?)?;

    let mut out = LaunchBusinessWxaappResult {
        app_id: opt_str(&fields, 2)?.unwrap_or_default(),
        path_and_query: opt_str(&fields, 3)?.unwrap_or_default(),
        path: opt_str(&fields, 7)?.unwrap_or_default(),
        ..Default::default()
    };
    if let Some(lite_raw) = p::optional_data(&fields, 8)? {
        if let Ok(lf) = p::decode(lite_raw) {
            out.lite_app_id = opt_str(&lf, 1)?.filter(|s| !s.is_empty());
            out.lite_app_page = opt_str(&lf, 2)?.filter(|s| !s.is_empty());
            out.lite_app_query = opt_str(&lf, 3)?.filter(|s| !s.is_empty());
        }
    }
    if let Some(err_raw) = p::optional_data(&fields, 9)? {
        if let Ok(ef) = p::decode(err_raw) {
            out.errcode = opt_u64(&ef, 1)?.unwrap_or(0) as i32;
            out.errmsg = opt_str(&ef, 2)?.unwrap_or_default();
        }
    }
    Ok(out)
}

pub async fn rpc_launch_business_wxaapp(
    rpc: &ExtensionRpcSession,
    business_type: &str,
    query: &str,
    referrer_appid: &str,
    referrer_url: &str,
) -> Result<LaunchBusinessWxaappResult> {
    let btype = business_type.to_owned();
    let q = query.to_owned();
    let ref_app = referrer_appid.to_owned();
    let ref_url = referrer_url.to_owned();
    rpc.call_cgi_guarded(
        move |state| {
            let base = wire::base_request(&state.device, state.uin, 0)?;
            let body = encode_launch_business_wxaapp_request(&base, &btype, &q, &ref_app, &ref_url, 1)?;
            Ok((CGI_LAUNCH_BIZ_WXA_APP, Cow::Borrowed(PATH_LAUNCH_BIZ_WXA_APP), body))
        },
        |_state, reply| decode_launch_business_wxaapp_response(reply),
        || Ok(()),
    )
    .await
    .context("launchbizwxaapp RPC failed")
}

pub async fn rpc_batch_get_download_urls(
    rpc: &ExtensionRpcSession,
    specs: &[DownloadUrlReqSpec],
    scene: u32,
) -> Result<Vec<DownloadUrlItem>> {
    rpc_batch_get_download_urls_with_client_version(rpc, specs, scene, None).await
}

/// Like [`rpc_batch_get_download_urls`], using an explicit [`DownloadRequestProfile`].
pub async fn rpc_batch_get_download_urls_with_profile(
    rpc: &ExtensionRpcSession,
    specs: &[DownloadUrlReqSpec],
    profile: DownloadRequestProfile,
) -> Result<Vec<DownloadUrlItem>> {
    let specs = specs.to_vec();
    let outer_cv = profile.outer_client_version;
    rpc.call_cgi_guarded_with_client_version(
        outer_cv,
        move |state| {
            let body =
                encode_batch_get_download_url_requests_with_profile(state, &specs, &profile)?;
            Ok((
                CGI_BATCH_GET_DOWNLOAD_URL,
                Cow::Borrowed(PATH_BATCH_GET_DOWNLOAD_URL),
                body,
            ))
        },
        |_state, reply| decode_batch_get_download_url_response(reply),
        || Ok(()),
    )
    .await
    .context("batchgetwxadownloadurl RPC failed")
}

/// Like [`rpc_batch_get_download_urls`], optionally overriding the outer packet client version.
pub async fn rpc_batch_get_download_urls_with_client_version(
    rpc: &ExtensionRpcSession,
    specs: &[DownloadUrlReqSpec],
    scene: u32,
    client_version_override: Option<u32>,
) -> Result<Vec<DownloadUrlItem>> {
    let specs = specs.to_vec();
    rpc.call_cgi_guarded_with_client_version(
        client_version_override,
        move |state| {
            let body = encode_batch_get_download_url_requests(state, &specs, scene)?;
            Ok((
                CGI_BATCH_GET_DOWNLOAD_URL,
                Cow::Borrowed(PATH_BATCH_GET_DOWNLOAD_URL),
                body,
            ))
        },
        |_state, reply| decode_batch_get_download_url_response(reply),
        || Ok(()),
    )
    .await
    .context("batchgetwxadownloadurl RPC failed")
}

/// Call `GetWxaAppCDNDownloadUrl` (CGI 1139) over direct MMTLS.
pub async fn rpc_get_wxa_cdn_download_url(
    rpc: &ExtensionRpcSession,
    spec: CdnDownloadUrlReqSpec,
) -> Result<CdnDownloadUrlResult> {
    rpc.call_cgi_guarded(
        move |state| {
            let body = encode_get_wxa_cdn_download_url_request(state, &spec)?;
            Ok((
                CGI_GET_WXA_CDN_DOWNLOAD_URL,
                Cow::Borrowed(PATH_GET_WXA_CDN_DOWNLOAD_URL),
                body,
            ))
        },
        |_state, reply| decode_get_wxa_cdn_download_url_response(reply),
        || Ok(()),
    )
    .await
    .context("getwxacdndownloadurl RPC failed")
}

pub async fn rpc_js_login(
    rpc: &ExtensionRpcSession,
    app_id: &str,
    scopes: &[String],
    version_type: u32,
    scene: u32,
) -> Result<JsLoginResult> {
    let aid = app_id.to_owned();
    let sc = scopes.to_vec();
    rpc.call_cgi_guarded(
        move |state| {
            let body = encode_js_login_request(state, &aid, &sc, version_type, scene)?;
            Ok((CGI_JS_LOGIN, Cow::Borrowed(PATH_JS_LOGIN), body))
        },
        |_state, reply| decode_js_login_response(reply),
        || Ok(()),
    )
    .await
    .context("js-login RPC failed")
}

pub async fn rpc_js_operate_wx_data(
    rpc: &ExtensionRpcSession,
    app_id: &str,
    data: &[u8],
    grant_scope: Option<&str>,
    version_type: u32,
    scene: u32,
) -> Result<JsOperateWxDataResult> {
    let aid = app_id.to_owned();
    let d = data.to_vec();
    let scope = grant_scope.filter(|s| !s.is_empty()).map(str::to_owned);
    let is_phone_api = serde_json::from_slice::<serde_json::Value>(data)
        .ok()
        .and_then(|v| {
            v.get("api_name")
                .and_then(|n| n.as_str())
                .map(|s| s == "webapi_getuserwxphone" || s == "webapi_getuserwxphone_realtime")
        })
        .unwrap_or(false);
    let use_cgi_1141 = is_phone_api && scope.is_none();
    let (cgi_id, cgi_path) = if use_cgi_1141 {
        (CGI_JS_GET_USER_WX_PHONE, PATH_JS_GET_USER_WX_PHONE)
    } else {
        (CGI_JS_OPERATE_WX_DATA, PATH_JS_OPERATE_WX_DATA)
    };
    rpc.call_cgi_guarded(
        move |state| {
            let body = if use_cgi_1141 {
                encode_js_get_user_wx_phone_request(state, &aid, &d)?
            } else {
                encode_js_operate_wx_data_request(
                    state,
                    &aid,
                    &d,
                    scope.as_deref(),
                    version_type,
                    scene,
                )?
            };
            Ok((cgi_id, Cow::Borrowed(cgi_path), body))
        },
        |_state, reply| decode_js_operate_wx_data_response(reply),
        || Ok(()),
    )
    .await
    .context("js-operatewxdata RPC failed")
}

/// Request once using the active account. Never retry a phone request with a
/// different device identity or endpoint on denial, timeout or an empty reply.
pub async fn rpc_js_get_user_wx_phone_ex(
    rpc: &ExtensionRpcSession,
    app_id: &str,
    is_realtime: bool,
    _version_type: u32,
    _scene: u32,
) -> Result<JsOperateWxDataResult> {
    let payload: &'static [u8] = if is_realtime {
        br#"{"api_name":"webapi_getuserwxphone_realtime","with_credentials":true}"#
    } else {
        br#"{"api_name":"webapi_getuserwxphone","with_credentials":true}"#
    };

    let aid = app_id.to_owned();
    rpc.call_cgi_guarded(
        move |state| {
            let body = encode_js_get_user_wx_phone_request(state, &aid, payload)?;
            Ok((
                CGI_JS_GET_USER_WX_PHONE,
                Cow::Borrowed(PATH_JS_GET_USER_WX_PHONE),
                body,
            ))
        },
        |_state, reply| decode_js_operate_wx_data_response(reply),
        || Ok(()),
    )
    .await
    .context("js-getuserwxphone RPC failed")
}

/// Request the user's WeChat-bound phone number via `CGI 1141` (`/cgi-bin/mmbiz-bin/js-getuserwxphone`).
pub async fn rpc_js_get_user_wx_phone(
    rpc: &ExtensionRpcSession,
    app_id: &str,
    grant_scope: Option<&str>,
    version_type: u32,
    scene: u32,
) -> Result<JsOperateWxDataResult> {
    if grant_scope.is_none_or(|s| s.is_empty()) {
        return rpc_js_get_user_wx_phone_ex(rpc, app_id, false, version_type, scene).await;
    }
    rpc_js_operate_wx_data(
        rpc,
        app_id,
        br#"{"api_name":"webapi_getuserwxphone","with_credentials":true}"#,
        grant_scope,
        version_type,
        scene,
    )
    .await
    .context("js-getuserwxphone RPC failed")
}

pub async fn rpc_get_wxa_usage_record(
    rpc: &ExtensionRpcSession,
    history_count: u32,
) -> Result<WxaUsageRecordList> {
    rpc.call_cgi_guarded(
        move |state| {
            let body = encode_get_wxa_usage_record_request(state, history_count)?;
            Ok((
                CGI_GET_WXA_USAGE_RECORD,
                Cow::Borrowed(PATH_GET_WXA_USAGE_RECORD),
                body,
            ))
        },
        |_state, reply| decode_get_wxa_usage_record_response(reply),
        || Ok(()),
    )
    .await
    .context("getwxausagerecord RPC failed")
}

/// Query Mini Program authorization settings via `CGI 1115` (`/cgi-bin/mmbiz-bin/wxaapp_getauthinfo`).
pub async fn rpc_wxa_get_auth_info(
    rpc: &ExtensionRpcSession,
    app_id: &str,
    username: Option<&str>,
) -> Result<WxaGetAuthInfoResult> {
    let aid = app_id.to_owned();
    let user = username.map(str::to_owned);
    rpc.call_cgi_guarded(
        move |state| {
            let body = encode_wxa_get_auth_info_request(state, &aid, user.as_deref())?;
            Ok((
                CGI_WXA_GET_AUTH_INFO,
                Cow::Borrowed(PATH_WXA_GET_AUTH_INFO),
                body,
            ))
        },
        |_state, reply| decode_wxa_get_auth_info_response(reply),
        || Ok(()),
    )
    .await
    .context("wxaapp_getauthinfo RPC failed")
}

/// Verify/refresh Mini Program login session via `CGI 1196` (`/cgi-bin/mmbiz-bin/js-refreshsession`).
pub async fn rpc_js_refresh_session(
    rpc: &ExtensionRpcSession,
    app_id: &str,
    version_type: u32,
    scene: u32,
) -> Result<JsRefreshSessionResult> {
    let aid = app_id.to_owned();
    rpc.call_cgi_guarded(
        move |state| {
            let body = encode_js_refresh_session_request(state, &aid, version_type, scene)?;
            Ok((
                CGI_JS_REFRESH_SESSION,
                Cow::Borrowed(PATH_JS_REFRESH_SESSION),
                body,
            ))
        },
        |_state, reply| decode_js_refresh_session_response(reply),
        || Ok(()),
    )
    .await
    .context("js-refreshsession RPC failed")
}

/// Request Mini Program scope authorization via `CGI 1157` (`/cgi-bin/mmbiz-bin/js-authorize`).
pub async fn rpc_js_authorize(
    rpc: &ExtensionRpcSession,
    app_id: &str,
    scopes: &[String],
    version_type: u32,
    scene: u32,
) -> Result<JsAuthorizeResult> {
    let aid = app_id.to_owned();
    let sc = scopes.to_vec();
    rpc.call_cgi_guarded(
        move |state| {
            let body = encode_js_authorize_request(state, &aid, &sc, version_type, scene)?;
            Ok((CGI_JS_AUTHORIZE, Cow::Borrowed(PATH_JS_AUTHORIZE), body))
        },
        |_state, reply| decode_js_authorize_response(reply),
        || Ok(()),
    )
    .await
    .context("js-authorize RPC failed")
}

/// Confirm or deny Mini Program scope authorization via `CGI 1158` (`/cgi-bin/mmbiz-bin/js-authorize-confirm`).
pub async fn rpc_js_authorize_confirm(
    rpc: &ExtensionRpcSession,
    app_id: &str,
    scopes: &[String],
    allow: bool,
    version_type: u32,
    scene: u32,
) -> Result<(i64, String)> {
    let aid = app_id.to_owned();
    let sc = scopes.to_vec();
    let opt = if allow { 1 } else { 2 };
    rpc.call_cgi_guarded(
        move |state| {
            let body =
                encode_js_authorize_confirm_request(state, &aid, &sc, opt, version_type, scene)?;
            Ok((
                CGI_JS_AUTHORIZE_CONFIRM,
                Cow::Borrowed(PATH_JS_AUTHORIZE_CONFIRM),
                body,
            ))
        },
        |_state, reply| decode_js_authorize_confirm_response(reply),
        || Ok(()),
    )
    .await
    .context("js-authorize-confirm RPC failed")
}

/// Download a `.wxapkg` from WeChat CDN over HTTPS and verify optional MD5.
const MAX_CDN_WXAPKG_BYTES: usize = 256 * 1024 * 1024;

pub async fn download_wxapkg_from_cdn(url: &str, expected_md5: Option<&str>) -> Result<Vec<u8>> {
    download_wxapkg_from_cdn_with_progress(url, expected_md5, || true, |_, _| {}).await
}

pub async fn download_wxapkg_from_cdn_with_progress(
    url: &str,
    expected_md5: Option<&str>,
    should_continue: impl Fn() -> bool,
    mut on_progress: impl FnMut(u64, Option<u64>),
) -> Result<Vec<u8>> {
    ensure!(should_continue(), "[cdn_download] cancelled");
    let parsed = url::Url::parse(url).context("Invalid CDN download URL")?;
    ensure!(
        parsed.scheme() == "https" || parsed.scheme() == "http",
        "Unsupported CDN scheme"
    );
    static CDN_CLIENT: std::sync::OnceLock<reqwest::Client> = std::sync::OnceLock::new();
    let client = if let Some(existing) = CDN_CLIENT.get() {
        existing
    } else {
        let built = reqwest::Client::builder()
            .no_proxy()
            .connect_timeout(std::time::Duration::from_secs(15))
            .read_timeout(std::time::Duration::from_secs(20))
            .build()
            .context("[cdn_download] client init")?;
        CDN_CLIENT.get_or_init(|| built)
    };
    let host = parsed.host_str().unwrap_or("?").to_string();
    let mut resp = client
        .get(parsed)
        .send()
        .await
        .with_context(|| format!("[cdn_download] request to {host} failed"))?;
    let status = resp.status();
    anyhow::ensure!(status.is_success(), "[cdn_download] {host} HTTP {status}");
    let total_bytes = resp.content_length().filter(|&len| len > 0);
    if let Some(total) = total_bytes {
        ensure!(
            total as usize <= MAX_CDN_WXAPKG_BYTES,
            "[cdn_download] {host} content-length {total} exceeds limit"
        );
    }
    let mut bytes = Vec::with_capacity(
        total_bytes
            .and_then(|t| usize::try_from(t).ok())
            .map_or(0, |t| t.min(8 * 1024 * 1024)),
    );
    on_progress(0, total_bytes);
    while let Some(chunk) = resp
        .chunk()
        .await
        .with_context(|| format!("[cdn_download] {host} stream chunk failed"))?
    {
        ensure!(should_continue(), "[cdn_download] cancelled");
        ensure!(
            bytes.len().saturating_add(chunk.len()) <= MAX_CDN_WXAPKG_BYTES,
            "[cdn_download] {host} body exceeds 256 MiB limit"
        );
        bytes.extend_from_slice(&chunk);
        on_progress(bytes.len() as u64, total_bytes);
    }
    ensure!(
        crate::crypto::package_digest_matches(&bytes, expected_md5),
        "Downloaded .wxapkg MD5 mismatch"
    );
    Ok(bytes)
}

/// One entry in a `BatchWxaAttrSyncRequest` (CGI 1192).
#[derive(Debug, Clone, Default)]
pub struct BatchWxaAttrSyncReqItem {
    pub username: Option<String>,
    pub app_id: Option<String>,
    pub last_attr_version: Option<Vec<u8>>,
}

/// Encode `BatchWxaAttrSyncRequest` (CGI 1192).
pub fn encode_batch_wxa_attr_sync_request(
    account: &AccountState,
    items: &[BatchWxaAttrSyncReqItem],
) -> Result<Vec<u8>> {
    ensure!(!items.is_empty(), "batchwxaattrsync items cannot be empty");
    let base = wire::base_request(&account.device, account.uin, 0)?;
    let mut parts = vec![p::bytes(1, &base)];
    for item in items {
        let mut req_parts = Vec::new();
        if let Some(user) = item.username.as_deref().filter(|s| !s.is_empty()) {
            req_parts.push(p::bytes(1, user.as_bytes()));
        }
        req_parts.push(p::bytes(
            2,
            item.last_attr_version.as_deref().unwrap_or(b""),
        ));
        if let Some(aid) = item.app_id.as_deref().filter(|s| !s.is_empty()) {
            req_parts.push(p::bytes(3, aid.as_bytes()));
        }
        let single = p::message(&req_parts)?;
        parts.push(p::bytes(2, &single));
    }
    p::message(&parts)
}

/// Decode `BatchWxaAttrSyncResponse` (CGI 1192).
pub fn decode_batch_wxa_attr_sync_response(raw: &[u8]) -> Result<Vec<MiniProgramMetadata>> {
    use base64::{engine::general_purpose::STANDARD, Engine as _};

    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "wxa_reply_too_large");
    let fields = p::decode(raw)?;
    ExtensionServiceRejected::check(ExtensionService::MiniProgram, p::base_code(&fields)?)?;

    let mut out = Vec::new();
    for field in fields.iter().filter(|f| f.number == 2) {
        if let p::Value::Bytes(entry_raw) = &field.value {
            let ef = p::decode(entry_raw)?;
            let mut meta = MiniProgramMetadata::default();
            if let Some(u) = opt_str(&ef, 1)? {
                meta.username = u;
            }
            if let Some(ver_bytes) = p::optional_data(&ef, 2)? {
                if !ver_bytes.is_empty() {
                    meta.last_attr_version_b64 = Some(STANDARD.encode(ver_bytes));
                }
            }
            for kv_field in ef.iter().filter(|f| f.number == 3) {
                if let p::Value::Bytes(kv_raw) = &kv_field.value {
                    let kv = p::decode(kv_raw)?;
                    let k = opt_str(&kv, 1)?.unwrap_or_default();
                    let v = opt_str(&kv, 2)?.unwrap_or_default();
                    apply_attr_kv(&mut meta, &k, &v);
                }
            }
            if meta.app_id.is_empty() {
                if let Some(a) = opt_str(&ef, 4)? {
                    meta.app_id = a;
                }
            }
            out.push(meta);
        }
    }
    Ok(out)
}

/// Batch-sync Mini Program metadata via `CGI 1192` (`/cgi-bin/mmbiz-bin/wxaattr/batchwxaattrsync`).
pub async fn rpc_batch_wxa_attr_sync(
    rpc: &ExtensionRpcSession,
    items: &[BatchWxaAttrSyncReqItem],
) -> Result<Vec<MiniProgramMetadata>> {
    let owned = items.to_vec();
    rpc.call_cgi_guarded(
        move |state| {
            let body = encode_batch_wxa_attr_sync_request(state, &owned)?;
            Ok((
                CGI_BATCH_WXA_ATTR_SYNC,
                Cow::Borrowed(PATH_BATCH_WXA_ATTR_SYNC),
                body,
            ))
        },
        |_state, reply| decode_batch_wxa_attr_sync_response(reply),
        || Ok(()),
    )
    .await
    .context("batchwxaattrsync RPC failed")
}

/// Decoded response from `CheckShortLinkResp` (CGI 4428).
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct CheckShortLinkResult {
    pub errcode: i64,
    pub errmsg: String,
    pub app_id: String,
    pub path: String,
    pub nickname: String,
    pub icon_url: String,
    pub app_version: u32,
    pub version_type: u32,
}

/// Encode `CheckShortLinkReq` (CGI 4428).
pub fn encode_check_short_link_request(
    account: &AccountState,
    short_link: &str,
    scene: u32,
    business_type: u32,
) -> Result<Vec<u8>> {
    let base = wire::base_request(&account.device, account.uin, 0)?;
    p::message(&[
        p::bytes(1, &base),
        p::bytes(2, short_link.as_bytes()),
        p::uint(5, u64::from(scene)),
        p::uint(6, u64::from(business_type)),
    ])
}

/// Decode `CheckShortLinkResp` (CGI 4428).
pub fn decode_check_short_link_response(raw: &[u8]) -> Result<CheckShortLinkResult> {
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "wxa_reply_too_large");
    let fields = p::decode(raw)?;
    ExtensionServiceRejected::check(ExtensionService::MiniProgram, p::base_code(&fields)?)?;
    let mut out = CheckShortLinkResult::default();
    if let Some(js_raw) = p::optional_data(&fields, 2)? {
        if let Ok(inner) = p::decode(js_raw) {
            if let Some(c) = opt_u64(&inner, 1)? {
                out.errcode = c as i64;
            }
            if let Some(m) = opt_str(&inner, 2)? {
                out.errmsg = m;
            }
        }
    }
    if let Some(info_raw) = p::optional_data(&fields, 3)? {
        if let Ok(info) = p::decode(info_raw) {
            out.app_id = opt_str(&info, 1)?.unwrap_or_default();
            out.path = opt_str(&info, 2)?.unwrap_or_default();
            out.app_version = opt_u64(&info, 3)?.unwrap_or(0) as u32;
            out.version_type = opt_u64(&info, 4)?.unwrap_or(0) as u32;
            out.nickname = opt_str(&info, 5)?.unwrap_or_default();
            out.icon_url = opt_str(&info, 6)?.unwrap_or_default();
        } else if let Some(s) = opt_str(&fields, 3)? {
            out.app_id = s;
        }
    }
    if out.app_id.is_empty() {
        out.app_id = opt_str(&fields, 4)?.unwrap_or_default();
    }
    Ok(out)
}

/// Resolve a `#小程序://` short link via `CGI 4428` (`/cgi-bin/mmbiz-bin/wxaapp/wxaapp_checkshortlink`).
pub async fn rpc_check_short_link(
    rpc: &ExtensionRpcSession,
    short_link: &str,
    scene: u32,
    business_type: u32,
) -> Result<CheckShortLinkResult> {
    let link = short_link.to_owned();
    rpc.call_cgi_guarded(
        move |state| {
            let body = encode_check_short_link_request(state, &link, scene, business_type)?;
            Ok((
                CGI_WXA_CHECK_SHORT_LINK,
                Cow::Borrowed(PATH_WXA_CHECK_SHORT_LINK),
                body,
            ))
        },
        |_state, reply| decode_check_short_link_response(reply),
        || Ok(()),
    )
    .await
    .context("wxaapp_checkshortlink RPC failed")
}

/// Encode `UpdateWxaUsageRecordRequest` (CGI 1149).
/// `record_type`: `1` = history/recent, `2` = star/favorite; `is_delete`: `true` to remove.
pub fn encode_update_wxa_usage_record_request(
    account: &AccountState,
    username: &str,
    version_type: u32,
    record_type: u32,
    scene: u32,
    is_delete: bool,
) -> Result<Vec<u8>> {
    // Verified against WeChat 8.0.81 UpdateWxaUsageRecordRequest:
    // 1 baseRequest, 2 scene, 3 isFromBackground, 4 versionType, 5 recordType,
    // 6 opType, 7 username, 8 reason.
    let base = wire::base_request(&account.device, account.uin, 0)?;
    let op_type = if is_delete { 2u64 } else { 1u64 };
    p::message(&[
        p::bytes(1, &base),
        p::uint(2, u64::from(scene)),
        p::uint(3, 0),
        p::uint(4, u64::from(version_type)),
        p::uint(5, u64::from(record_type)),
        p::uint(6, op_type),
        p::bytes(7, username.as_bytes()),
        p::uint(8, if is_delete { 1 } else { 0 }),
    ])
}

/// Decode `UpdateWxaUsageRecordResponse` (CGI 1149).
pub fn decode_update_wxa_usage_record_response(raw: &[u8]) -> Result<(i64, String)> {
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "wxa_reply_too_large");
    let fields = p::decode(raw)?;
    ExtensionServiceRejected::check(ExtensionService::MiniProgram, p::base_code(&fields)?)?;
    if let Some(js_raw) = p::optional_data(&fields, 2)? {
        return decode_jsapi_base_response(js_raw);
    }
    Ok((0, String::new()))
}

/// Star, unstar, or remove a Mini Program from usage records via `CGI 1149`.
pub async fn rpc_update_wxa_usage_record(
    rpc: &ExtensionRpcSession,
    username: &str,
    version_type: u32,
    record_type: u32,
    scene: u32,
    is_delete: bool,
) -> Result<(i64, String)> {
    let user = username.to_owned();
    rpc.call_cgi_guarded(
        move |state| {
            let body = encode_update_wxa_usage_record_request(
                state,
                &user,
                version_type,
                record_type,
                scene,
                is_delete,
            )?;
            Ok((
                CGI_UPDATE_WXA_USAGE_RECORD,
                Cow::Borrowed(PATH_UPDATE_WXA_USAGE_RECORD),
                body,
            ))
        },
        |_state, reply| decode_update_wxa_usage_record_response(reply),
        || Ok(()),
    )
    .await
    .context("updatewxausagerecord RPC failed")
}

/// Decoded response from `JSAPIPreVerifyResponse` (CGI 1093).
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct JsApiPreVerifyResult {
    pub errcode: i64,
    pub errmsg: String,
    pub verify_ok: bool,
}

/// Encode `JSAPIPreVerifyRequest` (CGI 1093).
pub fn encode_jsapi_preverify_request(
    account: &AccountState,
    app_id: &str,
    url: &str,
    jsapi_list: &[String],
    scene: u32,
) -> Result<Vec<u8>> {
    let base = wire::base_request(&account.device, account.uin, 0)?;
    let mut parts = vec![
        p::bytes(1, &base),
        p::bytes(2, url.as_bytes()),
        p::bytes(3, app_id.as_bytes()),
    ];
    for api in jsapi_list {
        parts.push(p::bytes(4, api.as_bytes()));
    }
    parts.push(p::uint(10, u64::from(scene)));
    p::message(&parts)
}

/// Decode `JSAPIPreVerifyResponse` (CGI 1093).
pub fn decode_jsapi_preverify_response(raw: &[u8]) -> Result<JsApiPreVerifyResult> {
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "wxa_reply_too_large");
    let fields = p::decode(raw)?;
    ExtensionServiceRejected::check(ExtensionService::MiniProgram, p::base_code(&fields)?)?;
    let mut out = JsApiPreVerifyResult::default();
    if let Some(js_raw) = p::optional_data(&fields, 2)? {
        let (c, m) = decode_jsapi_base_response(js_raw)?;
        out.errcode = c;
        out.errmsg = m;
        out.verify_ok = c == 0;
    } else {
        out.verify_ok = true;
    }
    Ok(out)
}

/// Pre-verify JSAPI permissions via `CGI 1093` (`/cgi-bin/mmbiz-bin/jsapi-preverify`).
pub async fn rpc_jsapi_preverify(
    rpc: &ExtensionRpcSession,
    app_id: &str,
    url: &str,
    jsapi_list: &[String],
    scene: u32,
) -> Result<JsApiPreVerifyResult> {
    let aid = app_id.to_owned();
    let u = url.to_owned();
    let apis = jsapi_list.to_vec();
    rpc.call_cgi_guarded(
        move |state| {
            let body = encode_jsapi_preverify_request(state, &aid, &u, &apis, scene)?;
            Ok((
                CGI_JSAPI_PREVERIFY,
                Cow::Borrowed(PATH_JSAPI_PREVERIFY),
                body,
            ))
        },
        |_state, reply| decode_jsapi_preverify_response(reply),
        || Ok(()),
    )
    .await
    .context("jsapi-preverify RPC failed")
}

// ---------------------------------------------------------------------------
// H5Auth (CGI 5805) + H5ExtTransfer (CGI 6673 / dynamic) + Mini Program Search
// ---------------------------------------------------------------------------

/// Dynamic transfer route returned in `H5AuthResponse.transfer_cgi_info_list`.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct TransferCgiRoute {
    pub scope: String,
    pub cgi_id: u16,
    pub cgi_url: String,
}

/// Cached `h5auth` token and dynamic transfer routing table.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct H5AuthSession {
    pub token: String,
    pub pub_key_token: String,
    pub expires_at_unix: u64,
    pub enable_dynamic_routing: bool,
    pub routes: Vec<TransferCgiRoute>,
    #[serde(default)]
    pub use_mac_profile: bool,
}

impl H5AuthSession {
    /// Returns `true` when the token is non-empty and has at least 30s remaining.
    pub fn is_valid(&self, now_unix: u64) -> bool {
        !self.token.is_empty() && self.expires_at_unix > now_unix.saturating_add(30)
    }

    /// Resolve the `(cgi_id, cgi_url)` for `scope`, falling back to default `h5exttransfer` (6673).
    pub fn resolve_route(&self, scope: &str) -> (u16, String) {
        if self.enable_dynamic_routing {
            if let Some(route) = self
                .routes
                .iter()
                .find(|r| r.scope == scope && r.cgi_id != 0 && !r.cgi_url.is_empty())
            {
                return (route.cgi_id, route.cgi_url.clone());
            }
        }
        (CGI_H5_EXT_TRANSFER, PATH_H5_EXT_TRANSFER.to_string())
    }
}

/// Decoded `JsApiResponse` inside `H5ExtTransferResponse`.
#[derive(Debug, Clone, Serialize, Deserialize, Default, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct H5ExtTransferReply {
    pub ret: i32,
    pub err_msg: String,
    pub resp_json: String,
}

/// One Mini Program item returned from online search.
#[derive(Debug, Clone, Serialize, Deserialize, Default, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct MiniProgramSearchItem {
    #[serde(default)]
    pub app_id: String,
    #[serde(default)]
    pub username: String,
    #[serde(default)]
    pub nickname: String,
    #[serde(default)]
    pub icon_url: String,
    #[serde(default)]
    pub description: String,
    #[serde(default)]
    pub page_path: String,
    #[serde(default)]
    pub category: String,
    #[serde(default)]
    pub score: String,
    #[serde(default)]
    pub app_version: u32,
    #[serde(default)]
    pub source_tag: String,
}

/// Paginated Mini Program online search result.
#[derive(Debug, Clone, Serialize, Deserialize, Default, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct MiniProgramSearchPage {
    #[serde(default)]
    pub items: Vec<MiniProgramSearchItem>,
    #[serde(default)]
    pub search_id: String,
    #[serde(default)]
    pub next_offset: u32,
    #[serde(default)]
    pub has_more: bool,
}

pub(crate) fn h5_mac_profile() -> DownloadRequestProfile {
    DownloadRequestProfile {
        client_version: Some(WXA_MAC_CLIENT_VERSION),
        device_type: Some(WXA_MAC_DEVICE_TYPE.to_string()),
        session_key_mode: SessionKeyMode::Account,
        outer_client_version: Some(WXA_MAC_CLIENT_VERSION as u32),
        outer_scene: None,
        request_source_scene: None,
    }
}

/// Encode `H5AuthRequest` (`CGI 5805`, `/cgi-bin/micromsg-bin/h5auth`) with the default profile.
///
/// Field layout verified against `wechat-protocol/src/channels.rs` and `wechat.arm64.dylib` (`0x20f5b98`):
/// - field 1: `BaseRequest`
/// - field 2: `H5_AUTH_CONTEXT` (`0xe100_1000`)
pub fn encode_h5_auth_request(account: &AccountState) -> Result<Vec<u8>> {
    encode_h5_auth_request_with_profile(account, &DownloadRequestProfile::default())
}

/// Encode `H5AuthRequest` (`CGI 5805`) with an explicit [`DownloadRequestProfile`].
pub fn encode_h5_auth_request_with_profile(
    account: &AccountState,
    profile: &DownloadRequestProfile,
) -> Result<Vec<u8>> {
    let base = if profile.client_version.is_none() && profile.device_type.is_none() {
        wire::base_request(&account.device, account.uin, 0)?
    } else {
        wxa_base_request(account, profile)?
    };
    wechat_ext_rpc::h5_auth_body(&base)
}

/// Decode `H5AuthResponse` (`CGI 5805`).
pub fn decode_h5_auth_response(raw: &[u8], now_unix: u64) -> Result<H5AuthSession> {
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "wxa_reply_too_large");
    let fields = p::decode(raw)?;
    ExtensionServiceRejected::check(ExtensionService::MiniProgram, p::base_code(&fields)?)?;
    let token = opt_str(&fields, 2)?.unwrap_or_default();
    let expired_secs = opt_u64(&fields, 3)?.unwrap_or(0);
    let pub_key_token = opt_str(&fields, 4)?.unwrap_or_default();
    let enable_dynamic_routing = opt_u64(&fields, 6)?.map(|v| v != 0).unwrap_or(true);
    let mut routes = Vec::new();
    let mut push_route = |entry_raw: &[u8]| {
        if let Ok(ef) = p::decode(entry_raw) {
            let scope = opt_str(&ef, 1).ok().flatten().unwrap_or_default();
            let cgi_id = opt_u64(&ef, 2).ok().flatten().unwrap_or(0) as u16;
            let cgi_url = opt_str(&ef, 3).ok().flatten().unwrap_or_default();
            if !scope.is_empty() && cgi_id != 0 && !cgi_url.is_empty() {
                routes.push(TransferCgiRoute {
                    scope,
                    cgi_id,
                    cgi_url,
                });
            }
        }
    };
    for field in fields.iter().filter(|f| f.number == 5) {
        if let p::Value::Bytes(list_raw) = &field.value {
            if let Ok(list_fields) = p::decode(list_raw) {
                for f in &list_fields {
                    if let p::Value::Bytes(entry_raw) = &f.value {
                        push_route(entry_raw);
                    }
                }
            }
            push_route(list_raw);
        }
    }
    Ok(H5AuthSession {
        token,
        pub_key_token,
        expires_at_unix: now_unix.saturating_add(expired_secs),
        enable_dynamic_routing,
        routes,
        use_mac_profile: false,
    })
}

fn inject_base_request_json(
    account: &AccountState,
    profile: &DownloadRequestProfile,
    req_json: &str,
) -> String {
    let Ok(mut val) = serde_json::from_str::<serde_json::Value>(req_json) else {
        return req_json.to_string();
    };
    let Some(obj) = val.as_object_mut() else {
        return req_json.to_string();
    };
    let client_version = profile
        .client_version
        .unwrap_or(account.device.client_version);
    let session_key_str = if account.session_key.is_empty() {
        String::new()
    } else {
        String::from_utf8_lossy(&account.session_key).into_owned()
    };
    let device_id_str = String::from_utf8_lossy(&account.device.device_id).into_owned();
    obj.insert(
        "BaseRequest".to_string(),
        serde_json::json!({
            "SessionKey": session_key_str,
            "Uin": account.uin,
            "DeviceID": device_id_str,
            "ClientVersion": client_version,
            "DeviceType": "",
            "Scene": 0,
        }),
    );
    val.to_string()
}

/// Encode `H5ExtTransferRequest` (`CGI 6673` / dynamic `/cgi-bin/micromsg-bin/transfer/...`).
pub fn encode_h5_ext_transfer_request(
    account: &AccountState,
    auth_token: &str,
    scope: &str,
    target_cgi_id: u32,
    target_url: &str,
    req_json: &str,
) -> Result<Vec<u8>> {
    encode_h5_ext_transfer_request_with_profile(
        account,
        auth_token,
        scope,
        target_cgi_id,
        target_url,
        req_json,
        &DownloadRequestProfile::default(),
        false,
        0,
    )
}

/// Encode `H5ExtTransferRequest` with an explicit [`DownloadRequestProfile`], optional
/// `"BaseRequest"` JSON injection (`0x20e88cc..0x20e8b80`), and `jsapi_control_byte` (field 6).
#[allow(clippy::too_many_arguments)]
pub fn encode_h5_ext_transfer_request_with_profile(
    account: &AccountState,
    auth_token: &str,
    scope: &str,
    target_cgi_id: u32,
    target_url: &str,
    req_json: &str,
    profile: &DownloadRequestProfile,
    inject_base_request: bool,
    control_byte: u64,
) -> Result<Vec<u8>> {
    let base = if profile.client_version.is_none() && profile.device_type.is_none() {
        wire::base_request(&account.device, account.uin, 0)?
    } else {
        wxa_base_request(account, profile)?
    };
    let body_json = if inject_base_request {
        Cow::Owned(inject_base_request_json(account, profile, req_json))
    } else {
        Cow::Borrowed(req_json)
    };
    let jsapi_req = p::message(&[
        p::bytes(1, target_url.as_bytes()),
        p::bytes(2, body_json.as_bytes()),
        p::uint(3, u64::from(target_cgi_id)),
    ])?;
    p::message(&[
        p::bytes(1, &base),
        p::bytes(2, &jsapi_req),
        p::bytes(3, auth_token.as_bytes()),
        p::bytes(5, H5_SEARCH_URL.as_bytes()),
        p::uint(6, control_byte),
        p::bytes(7, scope.as_bytes()),
        p::uint(10, 0),
    ])
}

/// Decode `H5ExtTransferResponse`.
pub fn decode_h5_ext_transfer_response(raw: &[u8]) -> Result<H5ExtTransferReply> {
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "wxa_reply_too_large");
    let fields = p::decode(raw)?;
    ExtensionServiceRejected::check(ExtensionService::MiniProgram, p::base_code(&fields)?)?;
    let mut out = H5ExtTransferReply::default();
    if let Some(resp_raw) = p::optional_data(&fields, 2)? {
        let rf = p::decode(resp_raw)?;
        if let Some(v) = opt_u64(&rf, 1)? {
            out.ret = v as i64 as i32;
        }
        out.err_msg = opt_str(&rf, 2)?.unwrap_or_default();
        out.resp_json = opt_str(&rf, 3)?.unwrap_or_default();
    }
    Ok(out)
}

/// Encode `WebSearchRequest` (`0x46f85c4`) for direct `mmsearch-bin` fallback calls.
pub fn encode_web_search_request(
    account: &AccountState,
    keyword: &str,
    offset: u32,
    business_type: u64,
    scene: u32,
    search_id: &str,
    session_id: &str,
) -> Result<Vec<u8>> {
    let _ = account;
    let mut parts = vec![
        p::uint(1, 0), // IsHomePage = 0
        p::bytes(2, keyword.as_bytes()),
        p::uint(3, u64::from(offset)),
        p::uint(4, business_type),
        p::uint(5, u64::from(WXA_SEARCH_CLI_VERSION)),
        p::uint(8, u64::from(scene)),
    ];
    if !search_id.is_empty() {
        parts.push(p::bytes(9, search_id.as_bytes()));
    }
    parts.push(p::uint(10, 1)); // SceneActionType = 1
    parts.push(p::bytes(19, b"zh_CN"));
    if !session_id.is_empty() {
        parts.push(p::bytes(21, session_id.as_bytes()));
    }
    parts.push(p::uint(26, 2)); // DisplayPattern = 2
    p::message(&parts)
}

/// Decode `WebSearchResponse` (`0x46f9398`): returns `(offset, json_str, has_more)`.
pub fn decode_web_search_response(raw: &[u8]) -> Result<(u32, String, bool)> {
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "wxa_reply_too_large");
    let fields = p::decode(raw)?;
    ExtensionServiceRejected::check(ExtensionService::MiniProgram, p::base_code(&fields)?)?;
    let offset = opt_u64(&fields, 3)?.unwrap_or(0) as u32;
    let json_str = opt_str(&fields, 4)?.unwrap_or_default();
    let has_more = opt_u64(&fields, 5)?.unwrap_or(0) != 0;
    Ok((offset, json_str, has_more))
}

/// Build the JSON payload matching WeChat 4.2.1 `xworker/search` (`lz(t)` + `accountWebSearch`).
pub fn build_wxa_search_json(
    keyword: &str,
    offset: u32,
    scene: u32,
    search_id: &str,
    session_id: &str,
) -> String {
    serde_json::json!({
        "CliVersion": WXA_SEARCH_CLI_VERSION,
        "Language": "zh_CN",
        "SessionID": session_id,
        "SugID": "",
        "searchID": search_id,
        "searchId": search_id,
        "SearchID": search_id,
        "IsHomePage": 0,
        "Keyword": keyword,
        "Offset": offset,
        "Scene": scene,
        "SceneActionType": 1,
        "BusinessType": WXA_SEARCH_BUSINESS_TYPE.to_string(),
        "ExtReqParams": [],
        "NumConditions": [],
        "TagInfo": {},
        "MatchUserList": [],
    })
    .to_string()
}

/// Build the PascalCase JSON payload matching WeChat 4.2.1 `xworker/search`
/// (`transferH5Data` converts all keys via `toUpperCaseFirstKeyForObj(Object.assign({}, y.ve(t), y.lz(t)))`).
pub fn build_wxa_pc_search_json(
    keyword: &str,
    offset: u32,
    scene: u32,
    search_id: &str,
    session_id: &str,
) -> String {
    serde_json::json!({
        "IsHomePage": 0,
        "Keyword": keyword,
        "Offset": offset,
        "BusinessType": WXA_SEARCH_BUSINESS_TYPE.to_string(),
        "CliVersion": WXA_SEARCH_CLI_VERSION,
        "Scene": scene,
        "SearchID": search_id,
        "SceneActionType": 1,
        "Language": "zh_CN",
        "SessionID": session_id,
        "SugID": "",
        "DisplayPattern": 2,
        "ExtReqParams": [],
        "NumConditions": [],
        "TagInfo": {},
        "MatchUserList": [],
    })
    .to_string()
}

/// Strip `<em class="highlight">...</em>` (and any HTML tags) + common entities from search snippets.
pub fn strip_search_highlight_tags(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let mut in_tag = false;
    for ch in input.chars() {
        match ch {
            '<' => in_tag = true,
            '>' => in_tag = false,
            _ if !in_tag => out.push(ch),
            _ => {}
        }
    }
    out.replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&nbsp;", " ")
        .trim()
        .to_string()
}

fn json_str_field<'a>(obj: &'a serde_json::Value, keys: &[&str]) -> Option<&'a str> {
    for k in keys {
        if let Some(s) = obj.get(*k).and_then(|v| v.as_str()) {
            let trimmed = s.trim();
            if !trimmed.is_empty() {
                return Some(trimmed);
            }
        }
    }
    None
}

fn json_u64_field(obj: &serde_json::Value, keys: &[&str]) -> Option<u64> {
    for k in keys {
        if let Some(v) = obj.get(*k) {
            if let Some(u) = v.as_u64() {
                return Some(u);
            }
            if let Some(s) = v.as_str().and_then(|s| s.trim().parse::<u64>().ok()) {
                return Some(s);
            }
        }
    }
    None
}

fn json_i64_field(obj: &serde_json::Value, keys: &[&str]) -> Option<i64> {
    for k in keys {
        if let Some(v) = obj.get(*k) {
            if let Some(i) = v.as_i64() {
                return Some(i);
            }
            if let Some(s) = v.as_str().and_then(|s| s.trim().parse::<i64>().ok()) {
                return Some(s);
            }
        }
    }
    None
}

fn unwrap_search_json_root(raw_json: &str) -> Option<serde_json::Value> {
    let trimmed = raw_json.trim();
    if trimmed.is_empty() {
        return None;
    }
    let mut root = serde_json::from_str::<serde_json::Value>(trimmed).ok()?;
    for envelope_key in ["Json", "json"] {
        if let Some(inner_val) = root.get(envelope_key).cloned() {
            if let Some(inner_str) = inner_val.as_str() {
                if let Ok(parsed) = serde_json::from_str::<serde_json::Value>(inner_str) {
                    root = parsed;
                    break;
                }
            } else if inner_val.is_object() {
                root = inner_val;
                break;
            }
        }
    }
    Some(root)
}

/// Inspect inner JSON response envelope for non-zero error codes (`ret`, `Ret`, `BaseResponse.Ret`,
/// `errcode`). Returns `Some((code, msg))` when the server rejected the search request inside JSON.
pub fn inspect_search_json_error(raw_json: &str) -> Option<(i64, String)> {
    let trimmed = raw_json.trim();
    if trimmed.is_empty() {
        return None;
    }
    let outer = serde_json::from_str::<serde_json::Value>(trimmed).ok()?;
    let check_obj = |obj: &serde_json::Value| -> Option<(i64, String)> {
        if let Some(code) = json_i64_field(obj, &["ret", "Ret", "errcode", "errCode"]) {
            if code != 0 {
                let msg = json_str_field(obj, &["errmsg", "errMsg", "err_msg", "ErrMsg"])
                    .unwrap_or_default()
                    .to_string();
                return Some((code, msg));
            }
        }
        if let Some(base) = obj
            .get("BaseResponse")
            .or_else(|| obj.get("baseResponse"))
            .or_else(|| obj.get("base_resp"))
        {
            if let Some(code) = json_i64_field(base, &["Ret", "ret"]) {
                if code != 0 {
                    let msg = base
                        .get("ErrMsg")
                        .and_then(|v| {
                            v.as_str()
                                .or_else(|| v.get("String").and_then(|s| s.as_str()))
                        })
                        .or_else(|| json_str_field(base, &["err_msg", "errmsg"]))
                        .unwrap_or_default()
                        .to_string();
                    return Some((code, msg));
                }
            }
        }
        None
    };

    if let Some(err) = check_obj(&outer) {
        return Some(err);
    }
    if let Some(inner) = unwrap_search_json_root(trimmed) {
        return check_obj(&inner);
    }
    None
}

fn normalize_wxa_username(raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.starts_with("gh_") && !trimmed.ends_with("@app") {
        format!("{trimmed}@app")
    } else {
        trimmed.to_string()
    }
}

fn nested_item_objects(doc: &serde_json::Value) -> impl Iterator<Item = &serde_json::Value> {
    [
        "jumpInfo",
        "jump_info",
        "weappInfo",
        "weapp_info",
        "basicInfo",
        "basic_info",
        "accountInfo",
        "account_info",
        "weapp",
        "miniProgramInfo",
    ]
    .into_iter()
    .filter_map(|k| doc.get(k).filter(|v| v.is_object()))
}

fn first_nested_str<'a>(doc: &'a serde_json::Value, keys: &[&str]) -> Option<&'a str> {
    json_str_field(doc, keys)
        .or_else(|| nested_item_objects(doc).find_map(|nested| json_str_field(nested, keys)))
}

fn first_nested_u64(doc: &serde_json::Value, keys: &[&str]) -> Option<u64> {
    json_u64_field(doc, keys)
        .or_else(|| nested_item_objects(doc).find_map(|nested| json_u64_field(nested, keys)))
}

fn looks_like_wxa_item(doc: &serde_json::Value, box_type: Option<u64>) -> bool {
    let username = first_nested_str(
        doc,
        &[
            "userName",
            "UserName",
            "user_name",
            "username",
            "miniProgramUserName",
            "weappUserName",
        ],
    );
    if username.is_some_and(|u| u.ends_with("@app")) {
        return true;
    }
    let app_id = first_nested_str(
        doc,
        &[
            "appID",
            "AppID",
            "appId",
            "AppId",
            "appid",
            "app_id",
            "weappAppid",
        ],
    );
    if app_id.is_some_and(|id| id.starts_with("wx")) {
        return true;
    }
    let jump_type = first_nested_u64(doc, &["jumpType", "JumpType", "jump_type"]);
    if jump_type == Some(2) {
        return true;
    }
    let has_weapp_markers = first_nested_str(
        doc,
        &[
            "weappUrl",
            "WeappUrl",
            "relativeURL",
            "weappPath",
            "miniProgramPath",
        ],
    )
    .is_some()
        || first_nested_u64(doc, &["weappVersion", "WeappVersion"]).is_some()
        || doc.get("isWeapp").and_then(|v| v.as_bool()) == Some(true)
        || json_str_field(doc, &["accTypeName"]).is_some_and(|s| s == "小程序");
    if has_weapp_markers && (username.is_some() || app_id.is_some()) {
        return true;
    }
    if let Some(bt) = box_type {
        // Explicit Mini Program / Mini Game / App account box types:
        // 262208 = MINI_PROGRAM, 524288 = MINI_GAME, 0x1001000 = MINI_PRGM_LIST,
        // 64 = APP_ACC, 19/23 = legacy search blocks.
        let is_wxa_box = matches!(bt, 262208 | 524288 | 0x1001000 | 64 | 19 | 23);
        if is_wxa_box && (username.is_some() || app_id.is_some()) {
            return true;
        }
        // W1W_ACCOUNT (`0x1000020`) mixed account box: accept `gh_...` when not marked as pure BIZ (`jumpType == 1`).
        if bt == 0x1000020 && jump_type != Some(1) && username.is_some_and(|u| u.starts_with("gh_"))
        {
            return true;
        }
    }
    false
}

fn extract_wxa_item(
    doc: &serde_json::Value,
    box_type: Option<u64>,
) -> Option<MiniProgramSearchItem> {
    if !looks_like_wxa_item(doc, box_type) {
        return None;
    }
    let app_id = first_nested_str(
        doc,
        &[
            "appID",
            "AppID",
            "appId",
            "AppId",
            "appid",
            "app_id",
            "weappAppid",
        ],
    )
    .unwrap_or_default()
    .to_string();
    let raw_username = first_nested_str(
        doc,
        &[
            "userName",
            "UserName",
            "user_name",
            "username",
            "miniProgramUserName",
            "weappUserName",
        ],
    )
    .unwrap_or_default();
    let username = if raw_username.is_empty() {
        String::new()
    } else {
        normalize_wxa_username(raw_username)
    };
    if app_id.is_empty() && username.is_empty() {
        return None;
    }
    let raw_name = first_nested_str(
        doc,
        &[
            "nickName",
            "NickName",
            "nickname",
            "title",
            "Title",
            "name",
            "weappName",
        ],
    )
    .or_else(|| {
        doc.get("source")
            .filter(|v| v.is_object())
            .and_then(|s| json_str_field(s, &["title", "nickName"]))
    })
    .unwrap_or_default();
    let nickname = strip_search_highlight_tags(raw_name);
    let icon_url = first_nested_str(
        doc,
        &[
            "headImgUrl",
            "HeadImgUrl",
            "headimgurl",
            "iconUrl",
            "IconUrl",
            "icon_url",
            "logoUrl",
            "avatar",
            "thumbUrl",
            "ThumbUrl",
        ],
    )
    .or_else(|| {
        doc.get("source")
            .filter(|v| v.is_object())
            .and_then(|s| json_str_field(s, &["iconUrl", "thumbUrl", "headImgUrl"]))
    })
    .unwrap_or_default()
    .to_string();
    let raw_desc = first_nested_str(
        doc,
        &[
            "desc",
            "Desc",
            "description",
            "signature",
            "Signature",
            "brief",
            "summary",
            "subTitle",
            "subtitle",
        ],
    )
    .unwrap_or_default();
    let description = strip_search_highlight_tags(raw_desc);
    let page_path = first_nested_str(
        doc,
        &[
            "relativeURL",
            "weappUrl",
            "WeappUrl",
            "weappPath",
            "path",
            "miniProgramPath",
        ],
    )
    .unwrap_or_default()
    .to_string();
    let category = json_str_field(doc, &["category", "tag", "tagName", "serviceType"])
        .map(strip_search_highlight_tags)
        .unwrap_or_default();
    let score = json_str_field(doc, &["scoreText", "score", "starRating"])
        .unwrap_or_default()
        .to_string();
    let app_version = first_nested_u64(
        doc,
        &["weappVersion", "WeappVersion", "appVersion", "version"],
    )
    .unwrap_or(0) as u32;
    let source_tag = doc
        .get("source")
        .and_then(|s| {
            if let Some(str_val) = s.as_str() {
                let t = str_val.trim();
                (!t.is_empty()).then_some(t)
            } else if s.is_object() {
                json_str_field(s, &["title", "relation", "desc"])
            } else {
                None
            }
        })
        .or_else(|| json_str_field(doc, &["friendUsed", "usedCountText", "accTypeName"]))
        .map(strip_search_highlight_tags)
        .unwrap_or_default();

    Some(MiniProgramSearchItem {
        app_id,
        username,
        nickname,
        icon_url,
        description,
        page_path,
        category,
        score,
        app_version,
        source_tag,
    })
}

fn collect_wxa_items_from_node(
    node: &serde_json::Value,
    inherited_box_type: Option<u64>,
    out: &mut Vec<MiniProgramSearchItem>,
    seen: &mut std::collections::HashSet<String>,
) {
    let box_type = json_u64_field(
        node,
        &[
            "real_type",
            "realType",
            "type",
            "businessType",
            "BusinessType",
        ],
    )
    .or_else(|| {
        node.get("boxExtraInfo")
            .or_else(|| node.get("boxExtInfo"))
            .and_then(|b| json_u64_field(b, &["real_type", "realType", "type"]))
    })
    .or(inherited_box_type);

    if let Some(item) = extract_wxa_item(node, box_type) {
        let dedup_key = if !item.app_id.is_empty() {
            format!("id:{}", item.app_id)
        } else {
            format!("u:{}", item.username)
        };
        if seen.insert(dedup_key) {
            out.push(item);
        }
    }

    for arr_key in [
        "data",
        "subBoxes",
        "items",
        "docs",
        "list",
        "result",
        "content",
        "boxList",
        "sections",
        "itemList",
        "weappList",
        "sugList",
        "preRenderData",
        "accounts",
    ] {
        if let Some(arr) = node.get(arr_key).and_then(|v| v.as_array()) {
            for child in arr {
                collect_wxa_items_from_node(child, box_type, out, seen);
            }
        }
    }
    for obj_key in ["data", "result", "box", "content"] {
        if let Some(child_obj) = node.get(obj_key).filter(|v| v.is_object()) {
            collect_wxa_items_from_node(child_obj, box_type, out, seen);
        }
    }
}

/// Parse search JSON returned by `accountwebsearch` / `mmpcwebsearch` / `WebSearchResponse.Json`.
pub fn parse_miniprogram_search_json(
    raw_json: &str,
    requested_offset: u32,
) -> MiniProgramSearchPage {
    let Some(root) = unwrap_search_json_root(raw_json) else {
        return MiniProgramSearchPage::default();
    };

    let search_id = json_str_field(&root, &["searchID", "searchId", "SearchID"])
        .unwrap_or_default()
        .to_string();
    let offset =
        json_u64_field(&root, &["offset", "Offset"]).unwrap_or(u64::from(requested_offset)) as u32;
    let continue_flag = json_u64_field(&root, &["continueFlag", "continue_flag", "hasMore"])
        .map(|v| v != 0)
        .or_else(|| {
            root.get("continueFlag")
                .or_else(|| root.get("hasMore"))
                .and_then(|v| v.as_bool())
        })
        .unwrap_or(false);
    let is_end = root.get("isEnd").and_then(|v| v.as_bool()).unwrap_or(false);

    let mut items = Vec::new();
    let mut seen = std::collections::HashSet::new();
    collect_wxa_items_from_node(&root, None, &mut items, &mut seen);

    let next_offset = if offset > requested_offset {
        offset
    } else {
        requested_offset.saturating_add(items.len() as u32)
    };
    let has_more = continue_flag && !is_end && !items.is_empty();

    MiniProgramSearchPage {
        items,
        search_id,
        next_offset,
        has_more,
    }
}

/// Obtain a short-lived `h5auth` token + dynamic transfer routing table via `CGI 5805`.
///
/// Tries the account's default device profile first; if rejected with a non-session-fatal
/// `ExtensionServiceRejected`, retries once with the Mac WeChat 4.2.1 profile.
pub async fn rpc_h5_auth(rpc: &ExtensionRpcSession) -> Result<H5AuthSession> {
    let now_unix = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    let default_res = rpc
        .call_cgi_guarded(
            |state| {
                let body = encode_h5_auth_request(state)?;
                Ok((CGI_H5_AUTH, Cow::Borrowed(PATH_H5_AUTH), body))
            },
            move |_state, reply| decode_h5_auth_response(reply, now_unix),
            || Ok(()),
        )
        .await;

    match default_res {
        Ok(session) => Ok(session),
        Err(err)
            if ExtensionServiceRejected::find(&err).is_some()
                && !wechat_ext_rpc::is_session_rejected_any(&err) =>
        {
            let mac = h5_mac_profile();
            let outer_cv = mac.outer_client_version;
            let mut session = rpc
                .call_cgi_guarded_with_client_version(
                    outer_cv,
                    move |state| {
                        let body = encode_h5_auth_request_with_profile(state, &mac)?;
                        Ok((CGI_H5_AUTH, Cow::Borrowed(PATH_H5_AUTH), body))
                    },
                    move |_state, reply| decode_h5_auth_response(reply, now_unix),
                    || Ok(()),
                )
                .await
                .context("h5auth RPC failed (mac profile)")?;
            session.use_mac_profile = true;
            Ok(session)
        }
        Err(err) => Err(err).context("h5auth RPC failed"),
    }
}

/// Forward a `mmsearch-bin` JSON request through `H5ExtTransfer` (`CGI 6673` or dynamic route).
#[allow(clippy::too_many_arguments)]
pub async fn rpc_h5_ext_transfer(
    rpc: &ExtensionRpcSession,
    auth: &H5AuthSession,
    scope: &str,
    target_cgi_id: u32,
    target_url: &str,
    req_json: &str,
    inject_base_request: bool,
    control_byte: u64,
) -> Result<H5ExtTransferReply> {
    let (cgi_id, cgi_path) = auth.resolve_route(scope);
    let token = auth.token.clone();
    let scope_owned = scope.to_owned();
    let url_owned = target_url.to_owned();
    let json_owned = req_json.to_owned();
    let profile = if auth.use_mac_profile {
        h5_mac_profile()
    } else {
        DownloadRequestProfile::default()
    };
    let outer_cv = profile.outer_client_version;
    rpc.call_cgi_guarded_with_client_version(
        outer_cv,
        move |state| {
            let body = encode_h5_ext_transfer_request_with_profile(
                state,
                &token,
                &scope_owned,
                target_cgi_id,
                &url_owned,
                &json_owned,
                &profile,
                inject_base_request,
                control_byte,
            )?;
            Ok((cgi_id, Cow::Owned(cgi_path), body))
        },
        |_state, reply| decode_h5_ext_transfer_response(reply),
        || Ok(()),
    )
    .await
    .context("h5exttransfer RPC failed")
}

/// Direct protobuf `WebSearchRequest` RPC fallback on `mmsearch-bin` CGIs.
#[allow(clippy::too_many_arguments)]
pub async fn rpc_web_search_direct(
    rpc: &ExtensionRpcSession,
    cgi_id: u16,
    path: &'static str,
    keyword: &str,
    offset: u32,
    business_type: u64,
    scene: u32,
    search_id: &str,
    session_id: &str,
) -> Result<(u32, String, bool)> {
    let kw = keyword.to_owned();
    let sid = search_id.to_owned();
    let sess = session_id.to_owned();
    rpc.call_cgi_guarded(
        move |state| {
            let body =
                encode_web_search_request(state, &kw, offset, business_type, scene, &sid, &sess)?;
            Ok((cgi_id, Cow::Borrowed(path), body))
        },
        |_state, reply| decode_web_search_response(reply),
        || Ok(()),
    )
    .await
    .context("websearch direct RPC failed")
}

/// Encode `GetRuntimeSessionRequest` (`CGI 3540`) with the account's default profile.
pub fn encode_get_runtime_session_request(account: &AccountState, app_id: &str) -> Result<Vec<u8>> {
    encode_get_runtime_session_request_with_profile(
        account,
        app_id,
        &DownloadRequestProfile::default(),
    )
}

/// Encode `GetRuntimeSessionRequest` (`CGI 3540`) with an explicit [`DownloadRequestProfile`].
///
/// Field layout verified against `WeChatAppEx Framework`:
/// - field 1: `BaseRequest` (message)
/// - field 2: runtime AppID (`WXA_RUNTIME_APP_ID`, string/bytes)
/// - field 3: `0` (varint)
pub fn encode_get_runtime_session_request_with_profile(
    account: &AccountState,
    app_id: &str,
    profile: &DownloadRequestProfile,
) -> Result<Vec<u8>> {
    ensure!(!app_id.trim().is_empty(), "wxa_appid_empty");
    let base = if profile.client_version.is_none() && profile.device_type.is_none() {
        wire::base_request(&account.device, account.uin, 0)?
    } else {
        wxa_base_request(account, profile)?
    };
    p::message(&[
        p::bytes(1, &base),
        p::bytes(2, app_id.trim().as_bytes()),
        p::uint(3, 0),
    ])
}

/// Decode `GetRuntimeSessionResponse` (`CGI 3540`) and return `session_id`.
pub fn decode_get_runtime_session_response(raw: &[u8]) -> Result<String> {
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "wxa_reply_too_large");
    let fields = p::decode(raw)?;
    ExtensionServiceRejected::check(ExtensionService::MiniProgram, p::base_code(&fields)?)?;
    let session_id = opt_str(&fields, 2)?.unwrap_or_default();
    ensure!(
        !session_id.trim().is_empty(),
        "getruntimesession returned empty session_id"
    );
    Ok(session_id)
}

/// Obtain a `wxaruntime` payment/bridge `session_id` via `CGI 3540`.
///
/// Tries the account's default device profile first; if rejected with a non-session-fatal
/// `ExtensionServiceRejected`, retries once with the Mac WeChat 4.2.1 profile.
pub async fn rpc_get_runtime_session(rpc: &ExtensionRpcSession, app_id: &str) -> Result<String> {
    let app_id_owned = app_id.trim().to_owned();
    ensure!(!app_id_owned.is_empty(), "wxa_appid_empty");

    let app_for_default = app_id_owned.clone();
    let default_res = rpc
        .call_cgi_guarded(
            move |state| {
                let body = encode_get_runtime_session_request(state, &app_for_default)?;
                Ok((
                    CGI_GET_RUNTIME_SESSION,
                    Cow::Borrowed(PATH_GET_RUNTIME_SESSION),
                    body,
                ))
            },
            |_state, reply| decode_get_runtime_session_response(reply),
            || Ok(()),
        )
        .await;

    match default_res {
        Ok(session_id) => Ok(session_id),
        Err(err)
            if ExtensionServiceRejected::find(&err).is_some()
                && !wechat_ext_rpc::is_session_rejected_any(&err) =>
        {
            let mac = h5_mac_profile();
            let outer_cv = mac.outer_client_version;
            rpc.call_cgi_guarded_with_client_version(
                outer_cv,
                move |state| {
                    let body = encode_get_runtime_session_request_with_profile(
                        state,
                        &app_id_owned,
                        &mac,
                    )?;
                    Ok((
                        CGI_GET_RUNTIME_SESSION,
                        Cow::Borrowed(PATH_GET_RUNTIME_SESSION),
                        body,
                    ))
                },
                |_state, reply| decode_get_runtime_session_response(reply),
                || Ok(()),
            )
            .await
            .context("getruntimesession RPC failed (mac profile)")
        }
        Err(err) => Err(err).context("getruntimesession RPC failed"),
    }
}
