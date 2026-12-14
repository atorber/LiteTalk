//! Declarative Mini Game code domains. Only a named game subpackage may be
//! installed, and it must not replace the bootstrap, workers or another root.
use crate::{game_plugins::sha256, MiniProgramMetadata, MiniProgramPackage};
use serde_json::{json, Value};
use std::collections::{BTreeMap, BTreeSet};

#[derive(Clone)]
struct Domain {
    name: String,
    root: String,
    role: &'static str,
}

fn clean_path(path: &str) -> bool {
    !path.is_empty()
        && path.len() <= 512
        && !path.starts_with("__")
        && !path.contains(['\\', '?', ':', '%', '#'])
        && !path.chars().any(char::is_control)
        && path.split('/').all(|p| !matches!(p, "" | "." | ".."))
}

fn root(value: &str) -> Option<String> {
    let path = value.strip_prefix("./").unwrap_or(value);
    let path = path.trim_end_matches('/');
    (clean_path(path) && path.len() <= 180 && !path.ends_with(".js")).then(|| format!("{path}/"))
}

fn game_config(pkg: &MiniProgramPackage) -> Value {
    pkg.get_file("/game.json")
        .filter(|v| v.len() <= 256 * 1024)
        .and_then(|b| serde_json::from_slice(b).ok())
        .unwrap_or(Value::Null)
}

fn domains(pkg: &MiniProgramPackage) -> (Vec<Domain>, BTreeSet<String>) {
    let mut excluded = BTreeSet::new();
    let config = game_config(pkg);
    let mut candidates = Vec::new();
    let subs = if pkg.config.sub_packages.is_empty() {
        config
            .get("subPackages")
            .or_else(|| config.get("subpackages"))
            .cloned()
            .unwrap_or_default()
    } else {
        json!(&pkg.config.sub_packages)
    };
    if let Some(items) = subs.as_array() {
        for item in items {
            let Some(path) = item["root"].as_str().and_then(root) else {
                continue;
            };
            excluded.insert(format!("/{path}"));
            if items.len() > 32 {
                continue;
            }
            let alias = item["name"]
                .as_str()
                .filter(|v| !v.is_empty())
                .unwrap_or(path.trim_end_matches('/'));
            if !clean_path(alias)
                || alias.len() > 180
                || item["independent"].as_bool() == Some(true)
            {
                continue;
            }
            candidates.push(Domain {
                name: alias.into(),
                root: path,
                role: "package",
            });
        }
    }
    for (field, role) in [("workers", "worker"), ("openDataContext", "shared")] {
        let v = pkg.config.extra.get(field).unwrap_or(&config[field]);
        let Some(path) = v.as_str().or_else(|| v["path"].as_str()).and_then(root) else {
            continue;
        };
        excluded.insert(format!("/{path}"));
        candidates.push(Domain {
            name: field.into(),
            root: path,
            role,
        });
    }
    // An alias may also be used as the root. Reject any ambiguous match.
    let mut result = Vec::new();
    for (i, d) in candidates.iter().enumerate() {
        if candidates.iter().enumerate().all(|(j, v)| {
            i == j
                || (d.name != v.name
                    && d.name != v.root.trim_end_matches('/')
                    && v.name != d.root.trim_end_matches('/')
                    && !d.root.starts_with(&v.root)
                    && !v.root.starts_with(&d.root))
        }) {
            result.push(d.clone())
        }
    }
    (result, excluded)
}

fn describe(pkg: &MiniProgramPackage, domain: &Domain) -> Value {
    let base = format!("/{}", domain.root);
    let mut files = Vec::new();
    let mut total = 0usize;
    let mut invalid = false;
    for (path, bytes) in pkg.files.range(base.clone()..) {
        let Some(relative) = path.strip_prefix(&base) else {
            break;
        };
        if !relative.ends_with(".js") {
            continue;
        }
        total = total.saturating_add(bytes.len());
        if files.len() >= 128
            || !clean_path(relative)
            || bytes.is_empty()
            || total > 8 * 1024 * 1024
        {
            invalid = true;
            break;
        }
        files.push(json!({"path":relative,"bytes":bytes.len(),"sha256":sha256(bytes)}));
    }
    let entry = if domain.role == "shared" {
        ["index.js", "game.js"]
    } else {
        ["game.js", "index.js"]
    };
    let entry = entry
        .into_iter()
        .find(|v| files.iter().any(|item| item["path"] == *v));
    let state = if invalid {
        "invalid"
    } else if files.is_empty() {
        "missing"
    } else if domain.role != "worker" && entry.is_none() {
        "invalid"
    } else {
        "ready"
    };
    json!({"name":domain.name,"root":domain.root,"role":domain.role,"state":state,"entry":entry,"files":if invalid{vec![]}else{files}})
}

pub(crate) fn plan(pkg: &MiniProgramPackage) -> (Value, BTreeSet<String>) {
    let (domains, excluded) = domains(pkg);
    let mut rows = Vec::new();
    for domain in domains {
        rows.push(describe(pkg, &domain));
    }
    (Value::Array(rows), excluded)
}

pub fn resolve(pkg: &MiniProgramPackage, name: &str) -> Option<(String, bool)> {
    let d = domains(pkg).0.into_iter().find(|d| {
        d.role == "package" && (name == d.name || name == d.root.trim_end_matches('/'))
    })?;
    let row = describe(pkg, &d);
    if row["state"] == "invalid" {
        return None;
    }
    Some((d.root.trim_end_matches('/').into(), row["state"] == "ready"))
}

/// Only live platform module metadata can trigger a remote game-code fetch.
pub fn permits(meta: &MiniProgramMetadata, app: &str, version: u32, root: &str) -> bool {
    if app.is_empty() || meta.app_id != app || version == 0 || version != meta.app_version {
        return false;
    }
    let mut modules = meta
        .modules
        .iter()
        .filter(|m| m.name.trim_matches('/') == root);
    let Some(m) = modules.next() else {
        return false;
    };
    let md5 = |s: &str| s.len() == 32 && s.bytes().all(|b| b.is_ascii_hexdigit());
    modules.next().is_none() && (md5(&m.md5) || m.widgets.iter().any(|w| md5(&w.md5)))
}

pub fn install(pkg: &mut MiniProgramPackage, root: &str, sub: MiniProgramPackage) -> Option<Value> {
    if !crate::runtime::is_mini_game(pkg) || pkg.app_id != sub.app_id || sub.files.len() > 2048 {
        return None;
    }
    let d = domains(pkg)
        .0
        .into_iter()
        .find(|d| d.role == "package" && root == d.root.trim_end_matches('/'))?;
    let base = format!("/{}", d.root);
    let qualified = sub.files.keys().any(|p| p.starts_with(&base));
    let mut total = 0usize;
    let mut staged = BTreeMap::new();
    for (path, bytes) in sub.files {
        if path == "/app-config.json" {
            continue;
        }
        let rel = if qualified {
            path.strip_prefix(&base)?
        } else {
            path.strip_prefix('/')?
        };
        total = total.checked_add(bytes.len())?;
        if !clean_path(rel) || total > 32 * 1024 * 1024 {
            return None;
        }
        let key = format!("{base}{rel}");
        if let Some(old) = pkg.files.get(&key) {
            if *old != bytes {
                return None;
            }
        } else if staged.insert(key, bytes).is_some() {
            return None;
        }
    }
    let names: Vec<_> = staged.keys().cloned().collect();
    pkg.files.extend(staged);
    let result = describe(pkg, &d);
    if result["state"] != "ready" {
        for name in names {
            pkg.files.remove(&name);
        }
        return None;
    }
    Some(result)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{MiniProgramLaunchContext, WxaModuleInfo};
    fn fixture(cfg: Value) -> MiniProgramPackage {
        let raw = MiniProgramPackage::build_plain_wxapkg(&[
            ("/game.json", cfg.to_string().as_bytes()),
            ("/game.js", b"void 1"),
            ("/shared/index.js", b"void 2"),
            ("/workers/a.js", b"void 3"),
            ("/parts/test/game.js", b"void 4"),
            ("/ordinary.js", b"void 5"),
        ])
        .unwrap();
        MiniProgramPackage::from_plain_wxapkg(&raw, "wx0000000000000001").unwrap()
    }
    #[test]
    fn game_resource_domains_are_excluded_from_main_and_bound_to_content() {
        let pkg = fixture(
            json!({"workers":{"path":"./workers"},"openDataContext":"shared/",
            "subpackages":[{"name":"feature","root":"parts/test"}],
            "navigateToMiniProgramAppIdList":["wx1234567890123456"]}),
        );
        let cfg = crate::runtime::build_official_wx_config_json(
            &pkg,
            &MiniProgramLaunchContext::default(),
            None,
        );
        let g = &cfg["__ltMiniGame"];
        assert_eq!(g["modules"].as_array().unwrap().len(), 1);
        assert_eq!(g["modules"][0]["path"], "/ordinary.js");
        assert_eq!(g["domains"].as_array().unwrap().len(), 3);
        assert_eq!(g["domains"][0]["entry"], "game.js");
        assert_eq!(g["domains"][0]["files"][0]["sha256"], sha256(b"void 4"));
        assert_eq!(g["domains"][1]["role"], "worker");
        assert_eq!(g["domains"][2]["role"], "shared");
        assert_eq!(
            cfg["navigateToMiniProgramAppIdList"][0],
            "wx1234567890123456"
        );
        assert_eq!(resolve(&pkg, "feature"), Some(("parts/test".into(), true)));
        assert!(resolve(&pkg, "workers").is_none());
        assert!(resolve(&pkg, "../parts/test").is_none());
    }
    #[test]
    fn game_resource_install_keeps_the_main_domain_immutable() {
        let mut pkg = fixture(json!({"subPackages":[{"name":"more","root":"extra"}]}));
        let ext = |rows: &[(&str, &[u8])]| {
            MiniProgramPackage::from_plain_wxapkg(
                &MiniProgramPackage::build_plain_wxapkg(rows).unwrap(),
                "wx0000000000000001",
            )
            .unwrap()
        };
        assert_eq!(resolve(&pkg, "more"), Some(("extra".into(), false)));
        assert!(install(&mut pkg, "missing", ext(&[("/game.js", b"void 0")])).is_none());
        assert!(install(
            &mut pkg,
            "extra",
            ext(&[("/extra/game.js", b"support"), ("/game.js", b"wrong")])
        )
        .is_none());
        assert!(install(&mut pkg, "extra", ext(&[("/lib.js", b"alone")])).is_none());
        assert!(pkg.get_file("/extra/lib.js").is_none());
        let valid = install(&mut pkg, "extra", ext(&[("/game.js", b"exports.value=1")])).unwrap();
        assert_eq!(valid["state"], "ready");
        assert_eq!(valid["root"], "extra/");
        assert!(install(&mut pkg, "extra", ext(&[("/extra/game.js", b"replace")])).is_none());
        assert_eq!(pkg.get_file("/game.js"), Some(b"void 1".as_slice()));
        assert_eq!(
            pkg.get_file("/extra/game.js"),
            Some(b"exports.value=1".as_slice())
        );
    }
    #[test]
    fn game_resource_rejects_ambiguous_or_unsigned_modules() {
        let pkg = fixture(
            json!({"subpackages":[{"root":"parts"},{"root":"parts/test"},{"root":"../escape"},
            {"root":"one","name":"two"},{"root":"two"}]}),
        );
        assert!(plan(&pkg).0.as_array().unwrap().is_empty());
        assert!(plan(&pkg).1.contains("/parts/test/"));
        let mut m = MiniProgramMetadata {
            app_id: pkg.app_id.clone(),
            app_version: 3,
            ..Default::default()
        };
        m.modules.push(WxaModuleInfo {
            name: "/extra/".into(),
            ..Default::default()
        });
        assert!(!permits(&m, &pkg.app_id, 3, "extra"));
        m.modules[0].md5 = "a".repeat(32);
        assert!(permits(&m, &pkg.app_id, 3, "extra"));
        assert!(!permits(&m, "other", 3, "extra"));
        assert!(!permits(&m, &pkg.app_id, 2, "extra"));
        assert!(!permits(&m, &pkg.app_id, 3, "wrong"));
        m.modules.push(m.modules[0].clone());
        assert!(!permits(&m, &pkg.app_id, 3, "extra"));
    }
}
