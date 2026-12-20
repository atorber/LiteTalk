//! Read-only forms from authenticated messages. Parsing does not fetch a
//! profile, contact a map provider, or assume any coordinate system.
use serde::Serialize;

#[derive(Clone, Debug, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SharedContact {
    pub username: String,
    pub nickname: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub alias: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub avatar_url: Option<String>,
    pub can_add_friend: bool,
}

/// Recognize the attribute-only shared-contact form; don't retain photo URLs
/// or any extra fields in `SharedContact`.
pub fn parse_shared_contact(content: &str) -> Option<SharedContact> {
    parse_shared_contact_ticket(content).map(|(card, _)| card)
}

/// Extract both display-safe `SharedContact` and optional private `antispamticket`
/// for Rust-side friend verification. Never serialize the ticket to display models.
pub fn parse_shared_contact_ticket(content: &str) -> Option<(SharedContact, Option<String>)> {
    let card = wechat_protocol::contact_card::parse_contact_card(42, content)?;
    let username = card.username.as_str();
    let nickname = card.nickname.as_deref().unwrap_or_default();
    let alias = card.alias.as_deref().unwrap_or_default().trim();
    if wechat_protocol::ordinary_identity(username).is_err()
        || nickname.len() > 4096
        || nickname.chars().any(char::is_control)
        || (!alias.is_empty() && wechat_protocol::ordinary_identity(alias).is_err())
    {
        return None;
    }
    let ticket = card
        .antispam_ticket
        .filter(|v| !v.trim().is_empty() && v.len() <= 65536 && !v.chars().any(char::is_control));
    let avatar_url = card
        .small_head_url
        .as_deref()
        .or(card.big_head_url.as_deref())
        .map(str::trim)
        .filter(|u| {
            let host = u
                .strip_prefix("https://")
                .or_else(|| u.strip_prefix("http://"))
                .and_then(|rest| rest.split(['/', '?', '#']).next())
                .unwrap_or("");
            let allowed_host = matches!(
                host,
                "wx.qlogo.cn"
                    | "thirdwx.qlogo.cn"
                    | "mmsns.qpic.cn"
                    | "shmmsns.qpic.cn"
                    | "wx.qpic.cn"
            );
            allowed_host
                && u.len() <= 2048
                && !u.chars().any(|c| c.is_control() || c.is_whitespace())
        })
        .map(|u| {
            if let Some(rest) = u.strip_prefix("http://") {
                format!("https://{rest}")
            } else {
                u.to_owned()
            }
        });
    let inner = username.strip_suffix("@stranger").unwrap_or(username);
    let can_add_friend = (!inner.is_empty() && !inner.contains('@')) ||
        (username.len() <= 256 && username.strip_suffix("@openim")
            .is_some_and(|s| !s.is_empty() && !s.contains('@')) &&
            ticket.as_ref().is_some_and(|value| wechat_protocol::openim::add_request(username, value).is_ok()));
    Some((
        SharedContact {
            username: username.into(),
            nickname: (!nickname.trim().is_empty()).then(|| nickname.to_owned()),
            alias: (!alias.is_empty()).then(|| alias.to_owned()),
            avatar_url,
            can_add_friend,
        },
        ticket,
    ))
}
