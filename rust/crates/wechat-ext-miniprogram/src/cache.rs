//! Persistent disk cache for Mini Program metadata (`WxaAttr`) and `.wxapkg` packages.
//!
//! Layout under `root`:
//! - `attrs/<app_id>.json` — `CachedWxaAttr` (metadata + `last_attr_version_b64` + `synced_at_ms`)
//! - `attrs/user_<username>.json` — `CachedUserMapping` (`{ "appId": "..." }`)
//! - `packages/<app_id>/<app_version>/__APP__.wxapkg`
//! - `packages/<app_id>/<app_version>/_<module>_.wxapkg`

use anyhow::{Context, Result};
use serde::{Deserialize, Serialize};
use std::fs;
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use crate::protocol::MiniProgramMetadata;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CachedWxaAttr {
    pub metadata: MiniProgramMetadata,
    pub synced_at_ms: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct CachedUserMapping {
    app_id: String,
}

pub const DEFAULT_MAX_CACHE_BYTES: u64 = 512 * 1024 * 1024;
pub const DEFAULT_MAX_CACHED_APPS: usize = 48;
pub const DEFAULT_MAX_ATTR_FILES: usize = 256;

#[derive(Debug, Clone)]
pub struct MiniProgramDiskCache {
    root: PathBuf,
    max_total_bytes: u64,
    max_cached_apps: usize,
    max_attr_files: usize,
}

impl MiniProgramDiskCache {
    pub fn new(root: impl Into<PathBuf>) -> Self {
        Self::with_limits(
            root,
            DEFAULT_MAX_CACHE_BYTES,
            DEFAULT_MAX_CACHED_APPS,
            DEFAULT_MAX_ATTR_FILES,
        )
    }

    pub fn with_limits(
        root: impl Into<PathBuf>,
        max_total_bytes: u64,
        max_cached_apps: usize,
        max_attr_files: usize,
    ) -> Self {
        Self {
            root: root.into(),
            max_total_bytes: max_total_bytes.max(1),
            max_cached_apps: max_cached_apps.max(1),
            max_attr_files: max_attr_files.max(2),
        }
    }

    pub fn root(&self) -> &Path {
        &self.root
    }

    fn attrs_dir(&self) -> PathBuf {
        self.root.join("attrs")
    }

    fn packages_dir(&self, app_id: &str) -> PathBuf {
        self.root.join("packages").join(sanitize_segment(app_id))
    }

    fn version_dir(&self, app_id: &str, app_version: u32) -> PathBuf {
        self.packages_dir(app_id).join(app_version.to_string())
    }

    fn attr_path(&self, app_id: &str) -> PathBuf {
        self.attrs_dir()
            .join(format!("{}.json", sanitize_segment(app_id)))
    }

    fn user_map_path(&self, username: &str) -> PathBuf {
        self.attrs_dir()
            .join(format!("user_{}.json", sanitize_segment(username)))
    }

    fn package_file_path(
        &self,
        app_id: &str,
        app_version: u32,
        module_name: Option<&str>,
    ) -> PathBuf {
        let trimmed = module_name.map(|m| m.trim_matches('/')).unwrap_or("");
        let filename = if trimmed.is_empty() || trimmed == "__APP__" {
            "__APP__.wxapkg".to_string()
        } else {
            format!("_{}_.wxapkg", sanitize_segment(trimmed))
        };
        self.version_dir(app_id, app_version).join(filename)
    }

    /// Load cached `WxaAttr` metadata by `app_id` or `username`.
    pub fn load_attr(&self, app_id: Option<&str>, username: Option<&str>) -> Option<CachedWxaAttr> {
        if let Some(aid) = app_id.map(str::trim).filter(|s| !s.is_empty()) {
            let path = self.attr_path(aid);
            if let Some(attr) = read_json::<CachedWxaAttr>(&path) {
                touch_modified(&path);
                return Some(attr);
            }
        }
        if let Some(user) = username.map(str::trim).filter(|s| !s.is_empty()) {
            let map_path = self.user_map_path(user);
            if let Some(mapped) = read_json::<CachedUserMapping>(&map_path) {
                touch_modified(&map_path);
                if !mapped.app_id.is_empty() {
                    let attr_path = self.attr_path(&mapped.app_id);
                    if let Some(attr) = read_json::<CachedWxaAttr>(&attr_path) {
                        touch_modified(&attr_path);
                        return Some(attr);
                    }
                }
            }
        }
        None
    }

    /// Persist `WxaAttr` metadata and optional username -> appId mapping atomically.
    pub fn save_attr(&self, meta: &MiniProgramMetadata) -> Result<()> {
        if meta.app_id.trim().is_empty() {
            return Ok(());
        }
        let attrs_dir = self.attrs_dir();
        fs::create_dir_all(&attrs_dir)
            .with_context(|| format!("create attrs dir {}", attrs_dir.display()))?;
        let record = CachedWxaAttr {
            metadata: meta.clone(),
            synced_at_ms: now_ms(),
        };
        let bytes = serde_json::to_vec(&record)?;
        let saved_attr_path = self.attr_path(&meta.app_id);
        write_atomic(&saved_attr_path, &bytes)?;
        let mut protected_names = vec![saved_attr_path.file_name().unwrap_or_default().to_owned()];
        if !meta.username.trim().is_empty() {
            let map_bytes = serde_json::to_vec(&CachedUserMapping {
                app_id: meta.app_id.clone(),
            })?;
            let saved_map_path = self.user_map_path(&meta.username);
            write_atomic(&saved_map_path, &map_bytes)?;
            protected_names.push(saved_map_path.file_name().unwrap_or_default().to_owned());
        }
        let _ = self.enforce_attr_limits(&protected_names);
        Ok(())
    }

    /// Game plugins are optional executable inputs. Check the read bound before
    /// allocating; delivery verifies the digest over exactly the returned bytes.
    pub(crate) fn game_plugin_bytes(&self, provider: &str, version: u32, limit: usize) -> Option<Vec<u8>> {
        use std::io::Read;
        let path = self.package_file_path(provider, version, Some("__PLUGINCODE__"));
        let file = fs::File::open(&path).ok()?;
        let meta = file.metadata().ok()?;
        if !meta.is_file() || meta.len() == 0 || meta.len() > limit as u64 {
            return None;
        }
        let mut bytes = Vec::with_capacity(meta.len() as usize);
        file.take(limit as u64 + 1).read_to_end(&mut bytes).ok()?;
        if bytes.len() as u64 == meta.len() {
            touch_modified(&path);
            Some(bytes)
        } else {
            None
        }
    }

    /// Load cached `.wxapkg` bytes if present and matching `expected_md5` (when provided).
    pub fn load_package_bytes(
        &self,
        app_id: &str,
        app_version: u32,
        module_name: Option<&str>,
        expected_md5: Option<&str>,
    ) -> Option<Vec<u8>> {
        if app_id.trim().is_empty() || app_version == 0 {
            return None;
        }
        let path = self.package_file_path(app_id, app_version, module_name);
        let bytes = read_file_bounded(&path, crate::wxapkg::MAX_PACKAGE_BYTES + 64)?;
        if bytes.is_empty() {
            let _ = fs::remove_file(&path);
            return None;
        }
        if !crate::crypto::package_digest_matches(&bytes, expected_md5) {
            let _ = fs::remove_file(&path);
            return None;
        }
        touch_modified(&path);
        Some(bytes)
    }

    /// Save `.wxapkg` bytes atomically, prune old version directories (keeping newest 2),
    /// and enforce global disk cache app-count and byte-capacity bounds via LRU eviction.
    pub fn save_package_bytes(
        &self,
        app_id: &str,
        app_version: u32,
        module_name: Option<&str>,
        bytes: &[u8],
    ) -> Result<()> {
        if app_id.trim().is_empty() || app_version == 0 || bytes.is_empty() {
            return Ok(());
        }
        let path = self.package_file_path(app_id, app_version, module_name);
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent)
                .with_context(|| format!("create package dir {}", parent.display()))?;
        }
        write_atomic(&path, bytes)?;
        let _ = self.prune_old_versions(app_id, 2);
        let protected = sanitize_segment(app_id);
        let _ = self.enforce_package_limits(Some(&protected));
        Ok(())
    }

    /// Enforce total cached app count and total `packages/` disk footprint by evicting
    /// least-recently-used app package directories first (never evicting `protected_app_dir`).
    pub fn enforce_package_limits(&self, protected_app_dir: Option<&str>) -> Result<()> {
        let pkg_root = self.root.join("packages");
        let Ok(entries) = fs::read_dir(&pkg_root) else {
            return Ok(());
        };
        struct AppUsage {
            name: String,
            path: PathBuf,
            bytes: u64,
            last_touch: SystemTime,
        }
        let mut apps: Vec<AppUsage> = Vec::new();
        let mut total_bytes: u64 = 0;

        for entry in entries.flatten() {
            let path = entry.path();
            if !path.is_dir() {
                continue;
            }
            let Some(name) = entry.file_name().to_str().map(str::to_string) else {
                continue;
            };
            let (bytes, latest) = dir_usage_and_latest_mtime(&path);
            if bytes == 0 {
                let _ = fs::remove_dir_all(&path);
                continue;
            }
            total_bytes = total_bytes.saturating_add(bytes);
            apps.push(AppUsage {
                name,
                path,
                bytes,
                last_touch: latest,
            });
        }

        if apps.len() <= self.max_cached_apps && total_bytes <= self.max_total_bytes {
            return Ok(());
        }

        apps.sort_by_key(|a| a.last_touch);
        let mut remaining_apps = apps.len();
        for app in apps {
            if remaining_apps <= self.max_cached_apps && total_bytes <= self.max_total_bytes {
                break;
            }
            if protected_app_dir == Some(app.name.as_str()) {
                continue;
            }
            if fs::remove_dir_all(&app.path).is_ok() {
                remaining_apps = remaining_apps.saturating_sub(1);
                total_bytes = total_bytes.saturating_sub(app.bytes);
            }
        }
        Ok(())
    }

    fn enforce_attr_limits(&self, protected_names: &[std::ffi::OsString]) -> Result<()> {
        let attrs_dir = self.attrs_dir();
        let Ok(entries) = fs::read_dir(&attrs_dir) else {
            return Ok(());
        };
        let mut files: Vec<(SystemTime, std::ffi::OsString, PathBuf)> = entries
            .flatten()
            .filter_map(|e| {
                let p = e.path();
                if p.extension().and_then(|s| s.to_str()) != Some("json") {
                    return None;
                }
                let meta = e.metadata().ok()?;
                if !meta.is_file() {
                    return None;
                }
                let mtime = meta.modified().unwrap_or(UNIX_EPOCH);
                Some((mtime, e.file_name(), p))
            })
            .collect();
        if files.len() <= self.max_attr_files {
            return Ok(());
        }
        files.sort_by_key(|(mtime, _, _)| *mtime);
        let mut remaining = files.len();
        for (_, fname, path) in files {
            if remaining <= self.max_attr_files {
                break;
            }
            if protected_names.iter().any(|p| p == &fname) {
                continue;
            }
            if fs::remove_file(&path).is_ok() {
                remaining = remaining.saturating_sub(1);
            }
        }
        Ok(())
    }

    /// Return the highest cached version number that has `__APP__.wxapkg` on disk.
    pub fn latest_cached_version(&self, app_id: &str) -> Option<u32> {
        let dir = self.packages_dir(app_id);
        let entries = fs::read_dir(dir).ok()?;
        entries
            .flatten()
            .filter_map(|e| {
                let ver: u32 = e.file_name().to_str()?.parse().ok()?;
                e.path().join("__APP__.wxapkg").is_file().then_some(ver)
            })
            .max()
    }

    /// Keep only the newest `keep_versions` version directories for `app_id`.
    pub fn prune_old_versions(&self, app_id: &str, keep_versions: usize) -> Result<()> {
        let dir = self.packages_dir(app_id);
        let Ok(entries) = fs::read_dir(&dir) else {
            return Ok(());
        };
        let mut versions: Vec<(u32, PathBuf)> = entries
            .flatten()
            .filter_map(|e| {
                let path = e.path();
                if !path.is_dir() {
                    return None;
                }
                let ver = e.file_name().to_str()?.parse::<u32>().ok()?;
                Some((ver, path))
            })
            .collect();
        if versions.len() <= keep_versions {
            return Ok(());
        }
        versions.sort_by(|a, b| b.0.cmp(&a.0));
        for (_, old_path) in versions.into_iter().skip(keep_versions) {
            let _ = fs::remove_dir_all(old_path);
        }
        Ok(())
    }

    /// Remove cached packages and metadata for a single `app_id`.
    pub fn clear_app(&self, app_id: &str) -> Result<()> {
        let aid = app_id.trim();
        if aid.is_empty() {
            return Ok(());
        }
        let pkg_dir = self.packages_dir(aid);
        if pkg_dir.exists() {
            fs::remove_dir_all(&pkg_dir)
                .with_context(|| format!("remove package cache {}", pkg_dir.display()))?;
        }
        let attr_file = self.attr_path(aid);
        if attr_file.exists() {
            let _ = fs::remove_file(&attr_file);
        }
        Ok(())
    }

    /// Remove all cached Mini Program packages and metadata under `root`.
    pub fn clear_all(&self) -> Result<()> {
        let pkg_root = self.root.join("packages");
        if pkg_root.exists() {
            fs::remove_dir_all(&pkg_root)
                .with_context(|| format!("remove packages dir {}", pkg_root.display()))?;
        }
        let attrs_dir = self.attrs_dir();
        if attrs_dir.exists() {
            fs::remove_dir_all(&attrs_dir)
                .with_context(|| format!("remove attrs dir {}", attrs_dir.display()))?;
        }
        Ok(())
    }

    /// Compute total cached bytes on disk across `packages/` and `attrs/`.
    pub fn total_size_bytes(&self) -> u64 {
        dir_usage_and_latest_mtime(&self.root.join("packages")).0
            + dir_usage_and_latest_mtime(&self.attrs_dir()).0
    }
}

fn dir_usage_and_latest_mtime(path: &Path) -> (u64, SystemTime) {
    let Ok(entries) = fs::read_dir(path) else {
        return (0, UNIX_EPOCH);
    };
    let mut bytes: u64 = 0;
    let mut latest = UNIX_EPOCH;
    for entry in entries.flatten() {
        let p = entry.path();
        if p.is_dir() {
            let (sub_bytes, sub_latest) = dir_usage_and_latest_mtime(&p);
            bytes = bytes.saturating_add(sub_bytes);
            if sub_latest > latest {
                latest = sub_latest;
            }
        } else if let Ok(meta) = entry.metadata() {
            bytes = bytes.saturating_add(meta.len());
            if let Ok(mtime) = meta.modified() {
                if mtime > latest {
                    latest = mtime;
                }
            }
        }
    }
    (bytes, latest)
}

fn touch_modified(path: &Path) {
    if let Ok(file) = fs::OpenOptions::new().write(true).open(path) {
        let _ = file.set_modified(SystemTime::now());
    }
}

fn sanitize_segment(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    for ch in raw.trim().chars() {
        if ch.is_ascii_alphanumeric() || matches!(ch, '_' | '-' | '.' | '@') {
            out.push(ch);
        } else {
            out.push('_');
        }
    }
    if out.is_empty() || out == "." || out == ".." {
        "_".to_string()
    } else {
        out
    }
}

const MAX_CACHE_JSON_BYTES: usize = 4 * 1024 * 1024;

fn read_file_bounded(path: &Path, max_bytes: usize) -> Option<Vec<u8>> {
    use std::io::Read;
    let file = fs::File::open(path).ok()?;
    let meta = file.metadata().ok()?;
    if !meta.is_file() || meta.len() > max_bytes as u64 {
        return None;
    }
    let mut bytes = Vec::with_capacity(meta.len() as usize);
    file.take(max_bytes as u64 + 1).read_to_end(&mut bytes).ok()?;
    (bytes.len() <= max_bytes).then_some(bytes)
}

fn read_json<T: for<'de> Deserialize<'de>>(path: &Path) -> Option<T> {
    let bytes = read_file_bounded(path, MAX_CACHE_JSON_BYTES)?;
    serde_json::from_slice(&bytes).ok()
}

fn write_atomic(path: &Path, bytes: &[u8]) -> Result<()> {
    let parent = path.parent().unwrap_or_else(|| Path::new("."));
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let tmp = parent.join(format!(
        ".tmp_{}_{}_{}",
        path.file_name().and_then(|s| s.to_str()).unwrap_or("file"),
        std::process::id(),
        nanos
    ));
    if let Err(err) = fs::write(&tmp, bytes) {
        let _ = fs::remove_file(&tmp);
        return Err(err.into());
    }
    if let Err(err) = fs::rename(&tmp, path) {
        let _ = fs::remove_file(&tmp);
        return Err(err.into());
    }
    Ok(())
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}
