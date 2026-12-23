//! `.wxapkg` binary container parser, builder, `app-config.json` model, and asset MIME lookup.

use anyhow::{ensure, Context, Result};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

use crate::crypto::decrypt_wxapkg_if_needed;

const FIRST_MARK: u8 = 0xBE;
const LAST_MARK: u8 = 0xED;
const HEADER_LEN: usize = 14;
const MAX_ENTRY_COUNT: usize = 65_535;
/// Defensive ceiling for a downloaded package. Current WeChat CDN packages
/// include the concatenated runtime bundles as well as per-chunk files, so a
/// real main package can be larger than 64 MiB (e.g. 美团外卖 v1076 is ~87 MiB).
pub(crate) const MAX_PACKAGE_BYTES: usize = 256 * 1024 * 1024;
const MAX_UNPACKED_PACKAGE_BYTES: usize = 256 * 1024 * 1024;

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct WindowConfig {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub navigation_bar_title_text: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub navigation_bar_background_color: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub navigation_bar_text_style: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub navigation_style: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub background_color: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub background_text_style: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub enable_pull_down_refresh: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub disable_swipe_back: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub home_button: Option<bool>,
    #[serde(default, flatten)]
    pub extra: BTreeMap<String, serde_json::Value>,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct PageConfigEntry {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub window: Option<WindowConfig>,
    #[serde(default)]
    pub using_components: BTreeMap<String, String>,
    #[serde(default, flatten)]
    pub extra: BTreeMap<String, serde_json::Value>,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct GlobalConfig {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub window: Option<WindowConfig>,
    #[serde(default)]
    pub using_components: BTreeMap<String, String>,
    #[serde(default, flatten)]
    pub extra: BTreeMap<String, serde_json::Value>,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct TabBarItem {
    #[serde(default)]
    pub page_path: String,
    #[serde(default)]
    pub text: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub icon_data: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub selected_icon_data: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub icon_path: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub selected_icon_path: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct TabBarConfig {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub custom: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub color: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub selected_color: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub background_color: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub border_style: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub position: Option<String>,
    #[serde(default)]
    pub list: Vec<TabBarItem>,
    #[serde(default, flatten)]
    pub extra: BTreeMap<String, serde_json::Value>,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct SubPackageEntry {
    #[serde(default)]
    pub root: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub name: Option<String>,
    #[serde(default)]
    pub pages: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub independent: Option<bool>,
    #[serde(default, flatten)]
    pub extra: BTreeMap<String, serde_json::Value>,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct AppConfig {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub entry_page_path: Option<String>,
    #[serde(default)]
    pub pages: Vec<String>,
    #[serde(default)]
    pub page: BTreeMap<String, PageConfigEntry>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub global: Option<GlobalConfig>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub tab_bar: Option<TabBarConfig>,
    #[serde(default, alias = "subpackages")]
    pub sub_packages: Vec<SubPackageEntry>,
    #[serde(default)]
    pub plugins: serde_json::Value,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub style: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub darkmode: Option<bool>,
    #[serde(default)]
    pub navigate_to_mini_program_app_id_list: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub window: Option<WindowConfig>,
    #[serde(default)]
    pub preload_rule: BTreeMap<String, serde_json::Value>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub lazy_code_loading: Option<String>,
    #[serde(default)]
    pub permission: serde_json::Value,
    #[serde(default)]
    pub required_background_modes: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub resizable: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub renderer: Option<serde_json::Value>,
    #[serde(default, flatten)]
    pub extra: BTreeMap<String, serde_json::Value>,
}

/// Parse `/app-config.json` resiliently so an unexpected field type on one key
/// never wipes `tabBar`, `pages`, `subPackages`, or `entryPagePath`.
pub fn parse_app_config(bytes: &[u8]) -> AppConfig {
    if let Ok(cfg) = serde_json::from_slice::<AppConfig>(bytes) {
        return cfg;
    }
    let Ok(serde_json::Value::Object(mut obj)) = serde_json::from_slice::<serde_json::Value>(bytes)
    else {
        return AppConfig::default();
    };
    fn take_typed<T: serde::de::DeserializeOwned + Default>(
        obj: &mut serde_json::Map<String, serde_json::Value>,
        keys: &[&str],
    ) -> T {
        for key in keys {
            if let Some(val) = obj.remove(*key) {
                if let Ok(parsed) = serde_json::from_value::<T>(val) {
                    return parsed;
                }
            }
        }
        T::default()
    }
    let entry_page_path = take_typed(&mut obj, &["entryPagePath"]);
    let pages = take_typed(&mut obj, &["pages"]);
    let page = take_typed(&mut obj, &["page"]);
    let global = take_typed(&mut obj, &["global"]);
    let tab_bar = take_typed(&mut obj, &["tabBar"]);
    let sub_packages = take_typed(&mut obj, &["subPackages", "subpackages"]);
    let plugins = take_typed(&mut obj, &["plugins"]);
    let style = take_typed(&mut obj, &["style"]);
    let darkmode = take_typed(&mut obj, &["darkmode"]);
    let navigate_to_mini_program_app_id_list =
        take_typed(&mut obj, &["navigateToMiniProgramAppIdList"]);
    let window = take_typed(&mut obj, &["window"]);
    let preload_rule = take_typed(&mut obj, &["preloadRule"]);
    let lazy_code_loading = take_typed(&mut obj, &["lazyCodeLoading"]);
    let permission = take_typed(&mut obj, &["permission"]);
    let required_background_modes = take_typed(&mut obj, &["requiredBackgroundModes"]);
    let resizable = take_typed(&mut obj, &["resizable"]);
    let renderer = obj.remove("renderer");
    let extra = obj.into_iter().collect();
    AppConfig {
        entry_page_path,
        pages,
        page,
        global,
        tab_bar,
        sub_packages,
        plugins,
        style,
        darkmode,
        navigate_to_mini_program_app_id_list,
        window,
        preload_rule,
        lazy_code_loading,
        permission,
        required_background_modes,
        resizable,
        renderer,
        extra,
    }
}

impl AppConfig {
    pub fn normalized_entry_page(&self) -> String {
        if let Some(entry) = self.entry_page_path.as_deref() {
            let trimmed = normalize_route(entry);
            if !trimmed.is_empty() {
                return trimmed;
            }
        }
        if let Some(first) = self
            .pages
            .iter()
            .map(|p| normalize_route(p))
            .find(|p| !p.is_empty())
        {
            return first;
        }
        if let Some(first) = self
            .page
            .keys()
            .map(|p| normalize_route(p))
            .find(|p| !p.is_empty())
        {
            return first;
        }
        for sp in &self.sub_packages {
            let root = sp.root.trim().trim_matches('/');
            for p in &sp.pages {
                let candidate = if root.is_empty() {
                    normalize_route(p)
                } else {
                    normalize_route(&format!("{root}/{}", p.trim().trim_start_matches('/')))
                };
                if !candidate.is_empty() {
                    return candidate;
                }
            }
        }
        "pages/index/index".to_string()
    }

    pub fn contains_route(&self, raw_route: &str) -> bool {
        let norm = normalize_route(raw_route);
        if norm.is_empty() {
            return false;
        }
        if self.entry_page_path.is_none()
            && self.pages.is_empty()
            && self.page.is_empty()
            && self.sub_packages.is_empty()
        {
            return true;
        }
        if self
            .entry_page_path
            .as_deref()
            .map(normalize_route)
            .as_deref()
            == Some(norm.as_str())
        {
            return true;
        }
        if self.pages.iter().any(|p| normalize_route(p) == norm) {
            return true;
        }
        if self.page.keys().any(|p| normalize_route(p) == norm) {
            return true;
        }
        for sp in &self.sub_packages {
            let root = sp.root.trim().trim_matches('/');
            for p in &sp.pages {
                let candidate = if root.is_empty() {
                    normalize_route(p)
                } else {
                    normalize_route(&format!("{root}/{}", p.trim().trim_start_matches('/')))
                };
                if candidate == norm {
                    return true;
                }
            }
        }
        false
    }
}

#[derive(Debug, Clone)]
pub struct MiniProgramPackage {
    pub app_id: String,
    pub files: BTreeMap<String, Vec<u8>>,
    pub config: AppConfig,
}

impl MiniProgramPackage {
    pub fn from_raw_wxapkg(raw: &[u8], app_id: &str) -> Result<Self> {
        let plain = decrypt_wxapkg_if_needed(raw, app_id)?;
        Self::from_plain_wxapkg(&plain, app_id)
    }

    pub fn from_plain_wxapkg(data: &[u8], app_id: &str) -> Result<Self> {
        Self::parse_plain(data, app_id, false)
    }

    pub(crate) fn from_game_plugin(raw: &[u8], provider: &str) -> Result<Self> {
        let plain = decrypt_wxapkg_if_needed(raw, provider)?;
        Self::parse_plain(&plain, provider, true)
    }

    fn parse_plain(data: &[u8], app_id: &str, game_plugin: bool) -> Result<Self> {
        ensure!(
            data.len() <= MAX_PACKAGE_BYTES,
            ".wxapkg exceeds size limit"
        );
        ensure!(data.len() >= HEADER_LEN + 4, ".wxapkg too small");
        ensure!(data[0] == FIRST_MARK, "Invalid .wxapkg first mark");
        ensure!(data[13] == LAST_MARK, "Invalid .wxapkg last mark");

        let info_len = u32::from_be_bytes([data[5], data[6], data[7], data[8]]) as usize;
        let body_len = u32::from_be_bytes([data[9], data[10], data[11], data[12]]) as usize;
        let table_end = HEADER_LEN
            .checked_add(info_len)
            .ok_or_else(|| anyhow::anyhow!(".wxapkg info_len overflow"))?;
        let declared_end = table_end
            .checked_add(body_len)
            .ok_or_else(|| anyhow::anyhow!(".wxapkg body_len overflow"))?;
        ensure!(
            declared_end <= data.len(),
            ".wxapkg header lengths exceed file size"
        );
        ensure!(
            table_end >= 18,
            ".wxapkg index table smaller than file_count header"
        );

        let file_count = u32::from_be_bytes([data[14], data[15], data[16], data[17]]) as usize;
        ensure!(
            file_count <= MAX_ENTRY_COUNT,
            ".wxapkg file count too large"
        );

        let mut cursor = 18usize;
        let mut files = BTreeMap::new();
        let mut decoded = 0usize;
        if game_plugin {
            ensure!(file_count <= 1024, "plugin file count exceeds limit");
        }

        for _ in 0..file_count {
            let name_len_end = cursor
                .checked_add(4)
                .ok_or_else(|| anyhow::anyhow!(".wxapkg index cursor overflow"))?;
            ensure!(
                name_len_end <= table_end,
                "Truncated .wxapkg entry name length"
            );
            let name_len = u32::from_be_bytes([
                data[cursor],
                data[cursor + 1],
                data[cursor + 2],
                data[cursor + 3],
            ]) as usize;
            cursor = name_len_end;
            let meta_end = cursor
                .checked_add(name_len)
                .and_then(|c| c.checked_add(8))
                .ok_or_else(|| anyhow::anyhow!(".wxapkg entry metadata overflow"))?;
            ensure!(
                meta_end <= table_end,
                "Truncated .wxapkg entry metadata"
            );
            let name_raw = std::str::from_utf8(&data[cursor..cursor + name_len])
                .context("Invalid UTF-8 path in .wxapkg")?;
            cursor += name_len;
            let offset = u32::from_be_bytes([
                data[cursor],
                data[cursor + 1],
                data[cursor + 2],
                data[cursor + 3],
            ]) as usize;
            let length = u32::from_be_bytes([
                data[cursor + 4],
                data[cursor + 5],
                data[cursor + 6],
                data[cursor + 7],
            ]) as usize;
            cursor = meta_end;

            let entry_end = offset
                .checked_add(length)
                .ok_or_else(|| anyhow::anyhow!("Out-of-bounds .wxapkg entry `{name_raw}`"))?;
            ensure!(
                offset >= table_end && entry_end <= data.len(),
                "Out-of-bounds .wxapkg entry `{name_raw}`"
            );
            decoded = decoded
                .checked_add(length)
                .ok_or_else(|| anyhow::anyhow!(".wxapkg unpacked payload overflow"))?;
            ensure!(
                decoded <= MAX_UNPACKED_PACKAGE_BYTES,
                ".wxapkg unpacked payload exceeds size limit"
            );
            let normalized = normalize_asset_path(name_raw);
            if game_plugin {
                // Reject aliases before the ordinary asset URL normalizer can
                // erase a query, duplicate root, or duplicate file name.
                let path = name_raw.strip_prefix('/').unwrap_or(name_raw);
                ensure!(
                    path.len() <= 768 && normalized.strip_prefix('/') == Some(path)
                        && !path.contains(['\\', ':', '%', '?', '#'])
                        && !path.chars().any(char::is_control)
                        && path.split('/').all(|p| !matches!(p, "" | "." | ".."))
                        && !files.contains_key(&normalized)
                        && entry_end <= declared_end
                        && decoded <= body_len,
                    "invalid plugin package entry"
                );
            }
            files.insert(normalized, data[offset..entry_end].to_vec());
        }

        let config = files
            .get("/app-config.json")
            .map(|bytes| parse_app_config(bytes))
            .unwrap_or_default();

        Ok(Self {
            app_id: app_id.to_string(),
            files,
            config,
        })
    }

    pub fn module_root(&self, name: &str) -> Option<&str> {
        let name = name.trim().trim_matches('/');
        self.config.sub_packages.iter().find_map(|sp| {
            let root = sp.root.trim().trim_matches('/');
            let alias = sp.name.as_deref().map(|s| s.trim().trim_matches('/'));
            (!name.is_empty()
                && !root.is_empty()
                && !root.contains('\\')
                && root.split('/').all(|part| !matches!(part, "" | "." | ".."))
                && (root == name || alias == Some(name)))
            .then_some(root)
        })
    }

    pub fn contains_module_code(&self, root: &str) -> bool {
        let prefix = format!("/{}/", root.trim_matches('/'));
        self.files
            .range(prefix.clone()..)
            .take_while(|(key, _)| key.starts_with(&prefix))
            .any(|(key, value)| {
                !value.is_empty() && (key.ends_with(".js") || key.ends_with(".html"))
            })
    }

    pub fn merge_subpackage(&mut self, sub: MiniProgramPackage) {
        for (k, v) in sub.config.page {
            self.config.page.entry(k).or_insert(v);
        }
        for (path, bytes) in sub.files {
            if path == "/app-config.json" {
                continue;
            }
            self.files.insert(path, bytes);
        }
    }

    /// Merge a downloaded plugin `.wxapkg` (`__PLUGINCODE__`) under `/__plugins__/<provider>/`.
    pub fn merge_plugin(&mut self, provider: &str, plugin: MiniProgramPackage) {
        let provider = provider.trim().trim_matches('/');
        if provider.is_empty()
            || !provider
                .bytes()
                .all(|c| c.is_ascii_alphanumeric() || c == b'_')
        {
            return;
        }
        for (path, bytes) in plugin.files {
            let trimmed = path.trim_start_matches('/');
            let relative = match trimmed
                .strip_prefix("__plugins__/")
                .or_else(|| trimmed.strip_prefix("__plugin__/"))
                .or_else(|| trimmed.strip_prefix("__extended__/"))
            {
                Some(value) => match value.split_once('/') {
                    Some((actual, rest)) if actual == provider => rest,
                    _ => continue,
                },
                None => trimmed,
            };
            if relative.contains('\\') || relative.split('/').any(|s| matches!(s, "" | "." | ".."))
            {
                continue;
            }
            self.files
                .insert(format!("/__plugins__/{provider}/{relative}"), bytes);
        }
    }

    pub fn get_file(&self, path: &str) -> Option<&[u8]> {
        let key = normalize_asset_path(path);
        self.files.get(&key).map(Vec::as_slice)
    }

    pub fn get_text(&self, path: &str) -> Option<String> {
        self.get_file(path)
            .map(|b| String::from_utf8_lossy(b).into_owned())
    }

    /// Build a valid plaintext `.wxapkg` container from `(path, bytes)` entries.
    pub fn build_plain_wxapkg(entries: &[(&str, &[u8])]) -> Result<Vec<u8>> {
        let mut table = Vec::new();
        table.extend_from_slice(&(entries.len() as u32).to_be_bytes());

        let mut normalized_entries = Vec::with_capacity(entries.len());
        let mut index_bytes_len = 4usize;
        for (path, content) in entries {
            let norm = normalize_asset_path(path);
            index_bytes_len += 4 + norm.len() + 8;
            normalized_entries.push((norm, *content));
        }

        let data_start = HEADER_LEN + index_bytes_len;
        let mut body = Vec::new();
        for (norm, content) in &normalized_entries {
            let offset = data_start + body.len();
            let length = content.len();
            table.extend_from_slice(&(norm.len() as u32).to_be_bytes());
            table.extend_from_slice(norm.as_bytes());
            table.extend_from_slice(&(offset as u32).to_be_bytes());
            table.extend_from_slice(&(length as u32).to_be_bytes());
            body.extend_from_slice(content);
        }

        let mut out = Vec::with_capacity(HEADER_LEN + table.len() + body.len());
        out.push(FIRST_MARK);
        out.extend_from_slice(&0u32.to_be_bytes());
        out.extend_from_slice(&(table.len() as u32).to_be_bytes());
        out.extend_from_slice(&(body.len() as u32).to_be_bytes());
        out.push(LAST_MARK);
        out.extend_from_slice(&table);
        out.extend_from_slice(&body);
        Ok(out)
    }
}

pub fn normalize_asset_path(path: &str) -> String {
    let trimmed = path.split(['?', '#']).next().unwrap_or(path).trim();
    let stripped = trimmed.trim_start_matches("./").trim_start_matches('/');
    if stripped.is_empty() {
        "/".to_string()
    } else {
        format!("/{stripped}")
    }
}

pub fn normalize_route(route: &str) -> String {
    let path_only = route.split(['?', '#']).next().unwrap_or(route).trim();
    let no_lead = path_only.trim_start_matches("./").trim_start_matches('/');
    no_lead.strip_suffix(".html").unwrap_or(no_lead).to_string()
}

pub fn mime_type_for_path(path: &str) -> &'static str {
    let lower = path
        .split(['?', '#'])
        .next()
        .unwrap_or(path)
        .to_ascii_lowercase();
    if lower.ends_with(".html") || lower.ends_with(".htm") {
        "text/html; charset=utf-8"
    } else if lower.ends_with(".js") {
        "application/javascript; charset=utf-8"
    } else if lower.ends_with(".json") {
        "application/json; charset=utf-8"
    } else if lower.ends_with(".css") || lower.ends_with(".wxss") {
        "text/css; charset=utf-8"
    } else if lower.ends_with(".png") {
        "image/png"
    } else if lower.ends_with(".jpg") || lower.ends_with(".jpeg") {
        "image/jpeg"
    } else if lower.ends_with(".gif") {
        "image/gif"
    } else if lower.ends_with(".webp") {
        "image/webp"
    } else if lower.ends_with(".svg") {
        "image/svg+xml"
    } else if lower.ends_with(".woff2") {
        "font/woff2"
    } else if lower.ends_with(".woff") {
        "font/woff"
    } else if lower.ends_with(".ttf") {
        "font/ttf"
    } else if lower.ends_with(".mp3") {
        "audio/mpeg"
    } else if lower.ends_with(".mp4") {
        "video/mp4"
    } else {
        "application/octet-stream"
    }
}
