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

#[derive(Debug, Clone)]
pub struct MiniProgramDiskCache {
    root: PathBuf,
}

impl MiniProgramDiskCache {
    pub fn new(root: impl Into<PathBuf>) -> Self {
        Self { root: root.into() }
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
            if let Some(attr) = read_json::<CachedWxaAttr>(&self.attr_path(aid)) {
                return Some(attr);
            }
        }
        if let Some(user) = username.map(str::trim).filter(|s| !s.is_empty()) {
            if let Some(mapped) = read_json::<CachedUserMapping>(&self.user_map_path(user)) {
                if !mapped.app_id.is_empty() {
                    if let Some(attr) = read_json::<CachedWxaAttr>(&self.attr_path(&mapped.app_id))
                    {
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
        write_atomic(&self.attr_path(&meta.app_id), &bytes)?;
        if !meta.username.trim().is_empty() {
            let map_bytes = serde_json::to_vec(&CachedUserMapping {
                app_id: meta.app_id.clone(),
            })?;
            write_atomic(&self.user_map_path(&meta.username), &map_bytes)?;
        }
        Ok(())
    }

    /// Game plugins are optional executable inputs. Check the read bound before
    /// allocating; delivery verifies the digest over exactly the returned bytes.
    pub(crate) fn game_plugin_bytes(&self, provider: &str, version: u32, limit: usize) -> Option<Vec<u8>> {
        use std::io::Read;
        let path = self.package_file_path(provider, version, Some("__PLUGINCODE__"));
        let file = fs::File::open(path).ok()?;
        let meta = file.metadata().ok()?;
        if !meta.is_file() || meta.len() == 0 || meta.len() > limit as u64 {
            return None;
        }
        let mut bytes = Vec::with_capacity(meta.len() as usize);
        file.take(limit as u64 + 1).read_to_end(&mut bytes).ok()?;
        (bytes.len() as u64 == meta.len()).then_some(bytes)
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
        let bytes = fs::read(&path).ok()?;
        if bytes.is_empty() {
            let _ = fs::remove_file(&path);
            return None;
        }
        if !crate::crypto::package_digest_matches(&bytes, expected_md5) {
            let _ = fs::remove_file(&path);
            return None;
        }
        Some(bytes)
    }

    /// Save `.wxapkg` bytes atomically and prune old version directories (keeping newest 2).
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
        fn dir_size(path: &Path) -> u64 {
            let Ok(entries) = fs::read_dir(path) else {
                return 0;
            };
            entries
                .flatten()
                .map(|e| {
                    let p = e.path();
                    if p.is_dir() {
                        dir_size(&p)
                    } else {
                        e.metadata().map(|m| m.len()).unwrap_or(0)
                    }
                })
                .sum()
        }
        dir_size(&self.root.join("packages")) + dir_size(&self.attrs_dir())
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

fn read_json<T: for<'de> Deserialize<'de>>(path: &Path) -> Option<T> {
    let bytes = fs::read(path).ok()?;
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
    fs::write(&tmp, bytes)?;
    fs::rename(&tmp, path)?;
    Ok(())
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}
