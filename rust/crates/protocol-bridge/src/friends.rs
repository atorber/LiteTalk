//! One verified discovery at a time. The account ticket stays private to
//! Rust, expires and is consumed only for the exact confirmed peer.
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{
    collections::HashSet,
    time::{Duration, Instant},
};
use wechat_protocol::{
    AccountLease, ContactPrivacySettings, ContactRequestTarget, ContactSearchResult,
    SendContactRequest,
};

const MAX_PEERS: usize = 512;
const MAX_OPERATIONS: usize = 1024;
const VALIDITY: Duration = Duration::from_secs(600);

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Intent {
    pub(crate) account: String,
    pub(crate) peer: String,
    pub(crate) reference: String,
    pub(crate) operation: String,
    pub(crate) greeting: String,
    pub(crate) privacy: Option<Privacy>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Privacy {
    chats_only: bool,
    hide_my_posts: bool,
    hide_their_posts: bool,
}

impl Privacy {
    pub(crate) fn settings(&self) -> Option<ContactPrivacySettings> {
        (self.chats_only || self.hide_my_posts || self.hide_their_posts).then_some(
            ContactPrivacySettings {
                chats_only: self.chats_only,
                hide_my_posts: self.hide_my_posts,
                hide_their_posts: self.hide_their_posts,
            },
        )
    }
}

struct Discovery {
    reference: String,
    target: ContactRequestTarget,
    fresh_until: Instant,
    lease: AccountLease,
}

#[derive(Default)]
pub(crate) struct Friends {
    discoveries: Vec<Discovery>,
    attempted: HashSet<String>,
    operations: HashSet<String>,
}

pub(crate) fn valid_query(value: &str) -> bool {
    let len = value.len();
    if !(1..=512).contains(&len) {
        return false;
    }
    let body = value.strip_prefix('+').unwrap_or(value);
    !body.is_empty()
        && body
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"_-".contains(&b))
}

fn safe_id(value: &str) -> bool {
    (1..=512).contains(&value.len()) && !value.chars().any(|c|
        c.is_whitespace() || c.is_control() ||
        matches!(c, '\u{061c}' | '\u{200e}' | '\u{200f}' | '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}'))
}

pub(crate) fn target_key(value: &str) -> Option<String> {
    if value.ends_with("@openim") {
        // Keep the suffix: an ordinary wxid with the same stem is a different peer.
        return (safe_id(value) && crate::native_session::directory_actions::enterprise(value))
            .then(|| value.to_lowercase());
    }
    let inner = value.strip_suffix("@stranger").unwrap_or(value);
    (safe_id(value) && !inner.is_empty() && !inner.contains('@')).then(|| inner.to_lowercase())
}

pub(crate) fn valid_greeting(value: &str) -> bool {
    value.len() <= 4096 && !value.chars().any(|c|
        c.is_control() || matches!(c, '\u{061c}' | '\u{200e}' | '\u{200f}' | '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}'))
}

impl Friends {
    pub(crate) fn clear_discovery(&mut self) {
        self.discoveries.clear();
    }

    pub(crate) fn remember(
        &mut self,
        account: &str,
        result: ContactSearchResult,
        lease: AccountLease,
        now: Instant,
    ) -> anyhow::Result<Value> {
        self.clear_discovery();
        let target = result.target;
        anyhow::ensure!(
            lease.current() && valid_query(&result.query) && safe_id(&target.username),
            "Invalid discovery result"
        );
        let can_request = target_key(&target.username)
            .is_some_and(|peer| peer != account.to_lowercase() && !self.attempted.contains(&peer))
            && !target.ticket.trim().is_empty()
            && matches!(target.scene, 1 | 3 | 15 | 17)
            && self.attempted.len() < MAX_PEERS
            && self.operations.len() < MAX_OPERATIONS;
        let reference = if can_request {
            Some(URL_SAFE_NO_PAD.encode(wechat_protocol::crypto::random::<24>()?))
        } else {
            None
        };
        let display = json!({
            "query":result.query,
            "peer":target.username,
            "reference":reference,
            "validForSeconds": if reference.is_some() { VALIDITY.as_secs() } else { 0 },
        });
        if let Some(reference) = reference {
            self.discoveries.push(Discovery {
                reference,
                target,
                fresh_until: now + VALIDITY,
                lease,
            });
        }
        Ok(display)
    }

    pub(crate) fn remember_rich(
        &mut self,
        account: &str,
        query: &str,
        matches: Vec<wechat_ext_compat::contact_ops::RichContactSearchMatch>,
        lease: AccountLease,
        now: Instant,
    ) -> anyhow::Result<Value> {
        self.clear_discovery();
        anyhow::ensure!(
            lease.current() && valid_query(query) && !matches.is_empty(),
            "Invalid discovery result"
        );
        let mut candidate_values = Vec::new();
        for item in matches.into_iter().take(16) {
            if !safe_id(&item.username) {
                continue;
            }
            let is_official =
                item.username.starts_with("gh_") || (item.verify_flag & 0x8) != 0;
            let can_request = !is_official
                && target_key(&item.username)
                    .is_some_and(|peer| {
                        peer != account.to_lowercase() && !self.attempted.contains(&peer)
                    })
                && !item.ticket.trim().is_empty()
                && matches!(item.scene, 1 | 3 | 15 | 17)
                && self.attempted.len() < MAX_PEERS
                && self.operations.len() < MAX_OPERATIONS;
            let reference = if can_request {
                Some(URL_SAFE_NO_PAD.encode(wechat_protocol::crypto::random::<24>()?))
            } else {
                None
            };
            let mut obj = serde_json::Map::new();
            obj.insert("query".into(), json!(query));
            obj.insert("peer".into(), json!(item.username));
            obj.insert("reference".into(), json!(reference));
            obj.insert(
                "validForSeconds".into(),
                json!(if reference.is_some() {
                    VALIDITY.as_secs()
                } else {
                    0
                }),
            );
            obj.insert("scene".into(), json!(item.scene));
            obj.insert("matchType".into(), json!(item.match_type));
            obj.insert("isOpenIM".into(), json!(item.username.ends_with("@openim")));
            obj.insert("verifyFlag".into(), json!(item.verify_flag));
            if let Some(ref nick) = item.nickname {
                obj.insert("nickname".into(), json!(nick));
            }
            if let Some(ref alias) = item.alias {
                obj.insert("alias".into(), json!(alias));
            }
            if let Some(ref avatar) = item.avatar_url {
                obj.insert("avatarUrl".into(), json!(avatar));
            }
            if let Some(sex) = item.sex {
                obj.insert("sex".into(), json!(sex));
            }
            if let Some(ref province) = item.province {
                obj.insert("province".into(), json!(province));
            }
            if let Some(ref city) = item.city {
                obj.insert("city".into(), json!(city));
            }
            if let Some(ref country) = item.country {
                obj.insert("country".into(), json!(country));
            }
            if let Some(ref sig) = item.signature {
                obj.insert("signature".into(), json!(sig));
            }
            if let Some(ref vinfo) = item.verify_info {
                obj.insert("verifyInfo".into(), json!(vinfo));
            }
            if let Some(ref app_id) = item.openim_app_id {
                obj.insert("openIMAppId".into(), json!(app_id));
            }
            if let Some(ref popup) = item.popup_info_msg {
                obj.insert("popupInfoMsg".into(), json!(popup));
            }
            if let Some(ref ref_token) = reference {
                self.discoveries.push(Discovery {
                    reference: ref_token.clone(),
                    target: ContactRequestTarget {
                        username: item.username,
                        ticket: item.ticket,
                        scene: item.scene,
                    },
                    fresh_until: now + VALIDITY,
                    lease: lease.clone(),
                });
            }
            candidate_values.push(Value::Object(obj));
        }
        anyhow::ensure!(!candidate_values.is_empty(), "No usable discovery match");
        let mut primary = match candidate_values.first().cloned() {
            Some(Value::Object(map)) => map,
            _ => unreachable!(),
        };
        if candidate_values.len() > 1 {
            primary.insert("candidates".into(), Value::Array(candidate_values));
        }
        Ok(Value::Object(primary))
    }

    pub(crate) fn remember_contact_card(
        &mut self,
        account: &str,
        target: ContactRequestTarget,
        display_query: String,
        lease: AccountLease,
        now: Instant,
    ) -> anyhow::Result<Value> {
        self.clear_discovery();
        anyhow::ensure!(
            lease.current() && safe_id(&target.username),
            "Invalid contact card target"
        );
        let can_request = target_key(&target.username)
            .is_some_and(|peer| peer != account.to_lowercase() && !self.attempted.contains(&peer))
            && !target.ticket.trim().is_empty()
            && matches!(target.scene, 1 | 3 | 15 | 17)
            && self.attempted.len() < MAX_PEERS
            && self.operations.len() < MAX_OPERATIONS;
        let reference = if can_request {
            Some(URL_SAFE_NO_PAD.encode(wechat_protocol::crypto::random::<24>()?))
        } else {
            None
        };
        let display = json!({
            "query": display_query,
            "peer": target.username,
            "reference": reference,
            "validForSeconds": if reference.is_some() { VALIDITY.as_secs() } else { 0 },
        });
        if let Some(reference) = reference {
            self.discoveries.push(Discovery {
                reference,
                target,
                fresh_until: now + VALIDITY,
                lease,
            });
        }
        Ok(display)
    }

    pub(crate) fn admit(
        &mut self,
        account: &str,
        intent: Intent,
        now: Instant,
    ) -> Result<(String, SendContactRequest, AccountLease), Outcome> {
        let Some(key) = target_key(&intent.peer) else {
            return Err(Outcome::NotSubmitted);
        };
        if account != intent.account
            || key == account.to_lowercase()
            || crate::text_send::client_id(intent.operation.as_bytes()) == 0
            || !valid_greeting(&intent.greeting)
            || (intent.peer.ends_with("@openim")
                && intent
                    .privacy
                    .as_ref()
                    .is_some_and(|p| p.chats_only || p.hide_my_posts))
        {
            return Err(Outcome::NotSubmitted);
        }
        if self.attempted.contains(&key) || self.operations.contains(&intent.operation) {
            return Err(Outcome::NeedsReview);
        }
        let Some(pos) = self.discoveries.iter().position(|found| {
            found.reference == intent.reference && found.target.username == intent.peer
        }) else {
            return Err(Outcome::NotSubmitted);
        };
        let found = &self.discoveries[pos];
        if now >= found.fresh_until
            || !found.lease.current()
            || self.attempted.len() >= MAX_PEERS
            || self.operations.len() >= MAX_OPERATIONS
        {
            return Err(Outcome::NotSubmitted);
        }
        let found = self.discoveries.swap_remove(pos);
        self.discoveries.clear();
        self.attempted.insert(key.clone());
        self.operations.insert(intent.operation);
        Ok((
            key,
            SendContactRequest {
                target: found.target,
                message: intent.greeting,
                privacy: intent.privacy.and_then(|choice| choice.settings()),
            },
            found.lease,
        ))
    }

    pub(crate) fn finish(&mut self, key: &str, outcome: Outcome) {
        // A proved rejection or local failure permits a new lookup and manual
        // confirmation. An uncertain or accepted request never replays.
        if matches!(outcome, Outcome::Rejected | Outcome::NotSubmitted) {
            self.attempted.remove(key);
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Outcome {
    Accepted,
    Added,
    Rejected,
    NotSubmitted,
    NeedsReview,
    AuthorizationEnded,
}

impl Outcome {
    pub(crate) fn kind(self) -> &'static str {
        match self {
            Self::Accepted => "friend_request_accepted",
            Self::Added => "friend_request_added",
            Self::Rejected => "rejected",
            Self::NotSubmitted => "not_submitted",
            Self::NeedsReview | Self::AuthorizationEnded => "needs_review",
        }
    }
}

/// Only a ticket held by the admitted discovery may be used. Service code
/// -44 is the sole authorization to submit the separate greeting request.
pub(crate) async fn send_wecom(
    client: &wechat_protocol::NativeClient,
    input: &SendContactRequest,
    check: impl Fn() -> anyhow::Result<()>,
) -> anyhow::Result<Outcome> {
    use crate::guarded_client::NativeClientGuardedExt;
    use wechat_protocol::{openim, NativeRequestNotSubmitted};
    let target = &input.target;
    let hide = input.privacy.as_ref().is_some_and(|p| p.hide_their_posts);
    let build = || -> anyhow::Result<_> {
        anyhow::ensure!(
            input
                .privacy
                .as_ref()
                .is_none_or(|p| !p.chats_only && !p.hide_my_posts),
            "Unsupported WeCom privacy"
        );
        Ok((
            openim::add_request(&target.username, &target.ticket)?,
            openim::verify_request(&target.username, &input.message, &target.ticket, hide)?,
        ))
    };
    let (add, verify) = build().map_err(|e| e.context(NativeRequestNotSubmitted))?;
    if target.scene == 17 {
        let raw = client
            .lookup_openim_contact_raw_guarded(&target.username, None, Some(&target.ticket), &check)
            .await?;
        let person = openim::decode_contact_reply(&raw, &target.username)?;
        if person.is_friend() {
            return Ok(Outcome::Added);
        }
    }
    let reply = client.contact_rpc_raw_guarded(&add, &check).await?;
    match openim::decode_add(&reply)? {
        openim::OpenImAddOutcome::Added => Ok(Outcome::Added),
        openim::OpenImAddOutcome::VerificationRequired => {
            let raw = client.contact_rpc_raw_guarded(&verify, check).await?;
            wechat_protocol::decode_contact_request(&raw)?;
            Ok(Outcome::Accepted)
        }
    }
}

#[cfg(test)]
mod wecom_tests {
    use super::*;
    #[test]
    fn wecom_friend_key_preserves_namespace_and_rejects_ambiguous_ids() {
        assert_eq!(target_key("A@openim").as_deref(), Some("a@openim"));
        assert_ne!(target_key("A@openim"), target_key("A@stranger"));
        for peer in [
            "@openim",
            "bad@x@openim",
            "x@im.chatroom",
            "x@kefu.openim",
            "x@openim@stranger",
        ] {
            assert!(target_key(peer).is_none());
        }
    }
}
