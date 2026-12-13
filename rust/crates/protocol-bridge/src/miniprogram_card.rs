//! Fresh shares from a running release Mini Program. This is a native
//! foreground action, never a JS bridge method or a way to forward raw XML.
use serde::Deserialize;
use std::collections::HashSet;
use wechat_ext_miniprogram::{normalize_route, AppConfig, MiniProgramSession};

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct MiniProgramCard {
    pub session_id: String,
    pub app_id: String,
    pub username: String,
    pub version: u32,
    pub title: String,
    pub description: String,
    pub path: String,
    pub thumb_url: String,
}

fn simple(value: &str) -> bool {
    !value.is_empty()
        && value
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || b"-_.".contains(&c))
}

fn public_path(path: &str, config: &AppConfig) -> bool {
    let (route, query) = path
        .split_once('?')
        .map_or((path, None), |(r, q)| (r, Some(q)));
    if path.len() > 1024
        || route.len() > 512
        || !route
            .split('/')
            .all(|part| part != ".." && part != "." && simple(part))
    {
        return false;
    }
    if let Some(query) = query {
        let mut seen = HashSet::new();
        for field in query.split('&') {
            let Some((key, value)) = field.split_once('=') else {
                return false;
            };
            if !matches!(key, "id" | "page" | "lang" | "v")
                || !seen.insert(key)
                || !simple(value)
                || value.len() > 128
            {
                return false;
            }
        }
    }
    let r = normalize_route(route);
    !r.is_empty()
        && (config
            .pages
            .iter()
            .chain(config.page.keys())
            .chain(config.entry_page_path.iter())
            .any(|p| normalize_route(p) == r)
            || config.sub_packages.iter().any(|pkg| {
                pkg.pages.iter().any(|p| {
                    normalize_route(&format!(
                        "{}/{}",
                        pkg.root.trim_end_matches('/'),
                        p.trim_start_matches('/')
                    )) == r
                })
            }))
}

impl MiniProgramCard {
    pub fn build(&self, account: &str, session: &MiniProgramSession) -> Option<String> {
        use crate::message_projection::{canonical_thumbnail, safe_link_text};
        use quick_xml::escape::escape;
        let meta = &session.metadata;
        let launch = &session.launch;
        let name = if meta.nickname.is_empty() {
            &meta.app_id
        } else {
            &meta.nickname
        };
        if session.session_id != self.session_id
            || launch.account_username.as_deref() != Some(account)
            || launch.is_built_in_demo
            || launch.local_wxapkg_base64.is_some()
            || launch.version_type != 0
            || meta.app_id != self.app_id
            || launch.app_id != self.app_id
            || session.package.app_id != self.app_id
            || !self
                .app_id
                .strip_prefix("wx")
                .is_some_and(|s| s.len() == 16 && s.bytes().all(|b| b.is_ascii_hexdigit()))
            || self.username != meta.username
            || !self.username.strip_suffix("@app").is_some_and(simple)
            || self.version != meta.app_version
            || !public_path(&self.path, &session.package.config)
            || [&self.title, &self.description, name].into_iter().any(|v| {
                !v.is_empty()
                    && (!safe_link_text(v, 1024)
                        || v.contains("://")
                        || v.contains("XME1:")
                        || v.to_lowercase().contains(".xmepriv"))
            })
            || self.title.trim().is_empty()
            || self.title.trim() != self.title
        {
            return None;
        }
        let cover = if self.thumb_url.is_empty() {
            String::new()
        } else {
            if self.thumb_url != meta.icon_url
                || !self.thumb_url.starts_with("https://")
                || self.thumb_url.contains(['?', '#'])
            {
                return None;
            }
            canonical_thumbnail(&self.thumb_url)?
        };
        let xml = format!(
            "<appmsg><type>33</type><title>{}</title><des>{}</des><sourcedisplayname>{}</sourcedisplayname>\
             <thumburl>{}</thumburl><weappinfo><username>{}</username><appid>{}</appid>\
             <pagepath>{}</pagepath><type>2</type><version>{}</version><sourcedisplayname>{}</sourcedisplayname></weappinfo></appmsg>",
            escape(&self.title), escape(&self.description), escape(name), escape(&cover), escape(&meta.username),
            escape(&meta.app_id), escape(&self.path), meta.app_version, escape(name)
        );
        let (kind, content) = wechat_protocol::forward::forward_app_msg_xml(account, &xml).ok()?;
        (kind == 33).then_some(content)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use wechat_ext_miniprogram::{
        MiniProgramLaunchContext, MiniProgramMetadata, MiniProgramPackage,
    };

    #[test]
    fn fresh_card_uses_bound_release_identity_and_declared_routes() {
        let id = "wx0123456789abcdef".to_owned();
        let mut session = MiniProgramSession {
            session_id: "unit".into(),
            launch: MiniProgramLaunchContext {
                app_id: id.clone(),
                account_username: Some("sender".into()),
                ..Default::default()
            },
            metadata: MiniProgramMetadata {
                app_id: id.clone(),
                username: "gh_unit@app".into(),
                nickname: "A & B".into(),
                app_version: 8,
                ..Default::default()
            },
            package: MiniProgramPackage {
                app_id: id.clone(),
                files: Default::default(),
                config: AppConfig {
                    pages: vec!["pages/home".into()],
                    ..Default::default()
                },
            },
            pending_phone_auth: None,
        };
        let mut card = MiniProgramCard {
            session_id: "unit".into(),
            app_id: id,
            username: "gh_unit@app".into(),
            version: 8,
            title: "A & B".into(),
            description: "example".into(),
            path: "pages/home?id=123&lang=zh".into(),
            thumb_url: String::new(),
        };
        let xml = card.build("sender", &session).unwrap();
        // Upstream supplies sibling appmsg/fromusername elements for the message envelope.
        let wrapped = format!("<msg>{xml}</msg>");
        let doc = roxmltree::Document::parse(&wrapped).unwrap();
        for (key, expected) in [
            ("title", "A & B"),
            ("pagepath", card.path.as_str()),
            ("username", "gh_unit@app"),
        ] {
            assert_eq!(
                doc.descendants()
                    .find(|n| n.has_tag_name(key))
                    .and_then(|n| n.text()),
                Some(expected)
            );
        }
        assert!(card.build("different", &session).is_none());
        for path in [
            "pages/missing",
            "pages/home?code=secret",
            "pages/home?id=1&id=2",
            "pages/../home",
            "pages/home?id=x%26y",
        ] {
            card.path = path.to_string();
            assert!(card.build("sender", &session).is_none());
        }
        card.path = "pages/home".into();
        card.thumb_url = "https://untrusted.invalid/cover".into();
        assert!(card.build("sender", &session).is_none());
        card.thumb_url.clear();
        session.launch.local_wxapkg_base64 = Some("AA==".into());
        assert!(card.build("sender", &session).is_none());
    }
}
