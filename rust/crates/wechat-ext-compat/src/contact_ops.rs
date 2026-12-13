//! Non-upstream contact preference & login stage helpers.

use anyhow::{ensure, Result};
use std::borrow::Cow;
use wechat_ext_rpc::{ExtensionRpcSession, ExtensionService, ExtensionServiceRejected};
use wechat_protocol::{
    controlled_contact_fields, ordinary_identity, protobuf as p, wire, ContactPrivacySettings,
    ContactRecord, Heartbeat, MAX_MESSAGE_BYTES,
};

/// Validated local + scanner IPv4 peer pair for iPhone LAN pairing.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct LanLoginPeer {
    pub local: std::net::IpAddr,
    pub scanner: std::net::IpAddr,
}

impl LanLoginPeer {
    pub fn new(local: std::net::IpAddr, scanner: std::net::IpAddr) -> Result<Self> {
        ensure!(local.is_ipv4() && scanner.is_ipv4(), "lan_ipv4_required");
        Ok(Self { local, scanner })
    }
}

/// Login completion stage marker for diagnostics without exposing secrets.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum LoginCompletionStage {
    Challenge,
    Request,
    Exchange,
    RedirectMap,
    RedirectExchange,
    Response,
    Account,
}

impl std::fmt::Display for LoginCompletionStage {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let stage = match self {
            Self::Challenge => "approved challenge",
            Self::Request => "credential request",
            Self::Exchange => "initial credential exchange",
            Self::RedirectMap => "authentication redirect response",
            Self::RedirectExchange => "redirected credential exchange",
            Self::Response => "credential response",
            Self::Account => "accepted account response",
        };
        write!(f, "Login completion: {stage}")
    }
}

impl std::error::Error for LoginCompletionStage {}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ThreadPreferenceFlags {
    pub pinned: Option<bool>,
    pub muted: Option<bool>,
    pub group_folded: Option<bool>,
    pub direct_folded: Option<bool>,
}

// Field 8 is only authoritative for bits covered by field 7. Upstream
// decodes the authenticated identity and field-89 controls; local readers
// decide which bits are required for their particular operation.
struct ContactFields {
    fields: Vec<p::Field>,
    controlled: Vec<u32>,
}

impl ContactFields {
    fn read(record: &ContactRecord) -> Result<Self> {
        ordinary_identity(&record.username)?;
        ensure!(
            record.raw.len() <= MAX_MESSAGE_BYTES,
            "Contact exceeds bound"
        );
        ensure!(
            wire::decode_contact_record(&record.raw)?.username == record.username,
            "contact_identity_mismatch"
        );
        Ok(Self {
            fields: p::decode(&record.raw)?,
            controlled: controlled_contact_fields(&record.raw)?,
        })
    }

    fn varint(&self, number: u32) -> Result<Option<u64>> {
        Ok(match p::optional(&self.fields, number)? {
            Some(p::Value::Varint(v)) => Some(*v),
            _ => None,
        })
    }

    fn flag(&self, number: u32) -> Result<Option<u32>> {
        Ok(self.varint(number)?.map(u32::try_from).transpose()?)
    }

    fn primary(&self) -> Result<Option<u32>> {
        if self.controlled.contains(&8) {
            Ok(None)
        } else {
            self.flag(8)
        }
    }

    fn covering(&self, required: u32) -> Result<Option<u32>> {
        if self
            .flag(7)?
            .is_some_and(|mask| mask & required == required)
        {
            self.primary()
        } else {
            Ok(None)
        }
    }
}

pub fn primary_flags_covering(record: &ContactRecord, required: u32) -> Option<u32> {
    ContactFields::read(record).ok()?.covering(required).ok()?
}

/// Read known conversation flags without interpreting omitted or controlled fields as false.
pub fn thread_preference_flags(record: &ContactRecord) -> Result<ThreadPreferenceFlags> {
    let group = record.username.ends_with("@chatroom")
        && crate::peer_identity::is_group_peer(&record.username);
    ensure!(
        group || !record.username.contains('@'),
        "ordinary_contact_required"
    );
    let snapshot = ContactFields::read(record)?;
    let mask = snapshot.flag(7)?;
    let primary = snapshot.primary()?;
    let pinned = if matches!(mask, Some(u32::MAX | 0x800)) || (!group && mask == Some(0xa00)) {
        primary.map(|flag| flag & 0x800 != 0)
    } else {
        None
    };
    let muted = if group {
        match snapshot
            .flag(17)?
            .filter(|_| !snapshot.controlled.contains(&17))
        {
            Some(0) => Some(true),
            Some(1) => Some(false),
            _ => None,
        }
    } else if matches!(mask, Some(u32::MAX | 0xa00 | 0x200)) {
        primary.map(|flag| flag & 0x200 != 0)
    } else {
        None
    };
    let group_folded = (group && mask == Some(u32::MAX))
        .then(|| primary.map(|flag| flag & 0x10000000 != 0))
        .flatten();
    let direct_folded = if !group
        && mask == Some(u32::MAX)
        && !snapshot.controlled.contains(&83)
        && matches!(snapshot.varint(82)?, Some(v) if v == u64::MAX || v == u64::from(u32::MAX))
    {
        snapshot.flag(83)?.map(|flag| flag & 0x80 != 0)
    } else {
        None
    };
    Ok(ThreadPreferenceFlags {
        pinned,
        muted,
        group_folded,
        direct_folded,
    })
}

const FRIEND_PRIVACY_MASK: u32 =
    ContactPrivacySettings::from_contact_flags(u32::MAX).contact_flags();

/// Extended profile details extracted from a `ModContact` protobuf record.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ContactProfileExtras {
    pub sex: Option<u32>,
    pub province: Option<String>,
    pub city: Option<String>,
    pub country: Option<String>,
    pub signature: Option<String>,
    pub source: Option<i32>,
    pub contact_create_time: Option<u32>,
    pub friend_privacy: Option<ContactPrivacySettings>,
}

fn clean_contact_text(bytes: &[u8], max_bytes: usize) -> Option<String> {
    let raw = std::str::from_utf8(bytes).ok()?.trim();
    if raw.is_empty() || raw.len() > max_bytes {
        return None;
    }
    if raw
        .chars()
        .any(|c| c.is_control() || matches!(c, '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}'))
    {
        return None;
    }
    Some(raw.to_owned())
}

/// Extract optional gender, region, signature, add-source, and friend privacy
/// settings from an authenticated `ModContact` record.
pub fn contact_profile_extras(record: &ContactRecord) -> Result<ContactProfileExtras> {
    ensure!(
        !crate::peer_identity::is_group_or_ambiguous(&record.username),
        "non_group_contact_required"
    );
    let snapshot = ContactFields::read(record)?;
    // An unreadable optional card field (e.g. obsolete pinyin data) must
    // not discard separately validated mobile fields or the flag mask.
    let profile = wechat_protocol::contact_card::decode_contact_card_profile(&record.raw).ok();
    let sex = profile
        .as_ref()
        .map(|p| p.sex)
        .filter(|v| matches!(v, 1 | 2));
    let province = profile
        .as_ref()
        .and_then(|p| clean_contact_text(p.province.as_bytes(), 128));
    let city = profile
        .as_ref()
        .and_then(|p| clean_contact_text(p.city.as_bytes(), 128));
    let signature = profile
        .as_ref()
        .and_then(|p| clean_contact_text(p.signature.as_bytes(), 512));
    // The card API only exposes a joined region_code, not the raw country.
    let country =
        p::optional_data(&snapshot.fields, 38)?.and_then(|raw| clean_contact_text(raw, 128));
    let signed_varint = |number| -> Result<Option<i32>> {
        Ok(snapshot.varint(number)?.and_then(|v| {
            let signed = v as u32 as i32;
            if v <= u32::MAX as u64 || (signed < 0 && v == signed as i64 as u64) {
                Some(signed).filter(|&s| s != 0)
            } else {
                None
            }
        }))
    };
    let source = match signed_varint(27)? {
        Some(v) => Some(v),
        None => signed_varint(18)?,
    };
    let contact_create_time = snapshot
        .varint(87)?
        .and_then(|v| u32::try_from(v).ok())
        .filter(|&t| t > 0);

    let friend_privacy = snapshot
        .covering(FRIEND_PRIVACY_MASK)?
        .map(ContactPrivacySettings::from_contact_flags);

    Ok(ContactProfileExtras {
        sex,
        province,
        city,
        country,
        signature,
        source,
        contact_create_time,
        friend_privacy,
    })
}

/// Mobile heartbeat replies may omit zero defaults for `next_interval` (field 2) or `selector` (field 3).
pub fn decode_mobile_heartbeat(input: &[u8]) -> Result<Heartbeat> {
    ensure!(
        input.len() <= MAX_MESSAGE_BYTES,
        "Heartbeat response exceeds bound"
    );
    let f = p::decode(input)?;
    let code = p::base_code(&f)?;
    ExtensionServiceRejected::check(ExtensionService::NativeEnvelope, code)?;
    let missing_interval = p::optional(&f, 2)?.is_none();
    let missing_selector = p::optional(&f, 3)?.is_none();
    if !missing_interval && !missing_selector {
        return wire::decode_heartbeat(input);
    }
    let mut normalized = input.to_vec();
    if missing_interval {
        normalized.extend(p::uint(2, 0));
    }
    if missing_selector {
        normalized.extend(p::uint(3, 0));
    }
    wire::decode_heartbeat(&normalized)
}

/// Send CGI `518` (`/cgi-bin/micromsg-bin/heartbeat`) via [`ExtensionRpcSession`]
/// using [`decode_mobile_heartbeat`].
pub async fn mobile_heartbeat_guarded<F>(
    rpc: &ExtensionRpcSession,
    cursor: &[u8],
    now_secs: u32,
    before_submit: F,
) -> Result<Heartbeat>
where
    F: FnOnce() -> Result<()>,
{
    let cursor = cursor.to_vec();
    rpc.call_cgi_guarded(
        move |state| {
            Ok((
                518,
                Cow::Borrowed("/cgi-bin/micromsg-bin/heartbeat"),
                wire::heartbeat_request_at(state, &cursor, now_secs)?,
            ))
        },
        |_, reply| decode_mobile_heartbeat(reply),
        before_submit,
    )
    .await
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn mobile_heartbeat_accepts_omitted_zero_defaults() {
        let base_ok = p::message(&[p::uint(1, 0)]).unwrap();
        let raw = p::message(&[p::bytes(1, &base_ok)]).unwrap();
        let beat = decode_mobile_heartbeat(&raw).unwrap();
        assert_eq!(beat.next_interval, 0);
        assert_eq!(beat.selector, 0);
        let partial = p::message(&[raw.clone(), p::uint(3, 17)]).unwrap();
        assert_eq!(decode_mobile_heartbeat(&partial).unwrap().selector, 17);
        let complete = p::message(&[partial, p::uint(2, 44)]).unwrap();
        assert_eq!(
            decode_mobile_heartbeat(&complete).unwrap().next_interval,
            44
        );
        for malformed in [
            p::bytes(2, b"x"),
            p::uint(3, u64::MAX),
            [p::uint(2, 1), p::uint(2, 2)].concat(),
        ] {
            assert!(decode_mobile_heartbeat(&[raw.clone(), malformed].concat()).is_err());
        }
        let err = decode_mobile_heartbeat(&p::bytes(1, &p::int32(1, -13)))
            .err()
            .unwrap();
        assert!(ExtensionServiceRejected::find(&err).is_some());
    }

    #[test]
    fn contact_card_fields_keep_mobile_limits_and_raw_country() {
        let raw = [
            p::bytes(1, &p::bytes(1, b"peer")),
            p::uint(5, 2),
            p::bytes(19, &[b'a'; 129]),
            p::bytes(20, "city\u{202e}".as_bytes()),
            p::bytes(21, b"one\ntwo"),
            p::bytes(38, b"A_B"),
            p::uint(18, 9),
            p::uint(7, u32::MAX.into()),
            p::uint(8, 1),
            p::bytes(89, &p::bytes(2, &p::bytes(4, &p::uint(1, 8)))),
        ]
        .concat();
        let mut record = wire::decode_contact_record(&raw).unwrap();
        let extras = contact_profile_extras(&record).unwrap();
        assert_eq!(extras.sex, Some(2));
        assert!(extras.province.is_none() && extras.city.is_none() && extras.signature.is_none());
        assert_eq!(extras.country.as_deref(), Some("A_B"));
        assert_eq!(extras.source, Some(9));
        assert!(extras.friend_privacy.is_none());
        record.raw.extend(p::bytes(4, &p::bytes(1, &[0xff])));
        let partial = contact_profile_extras(&record).unwrap();
        assert_eq!(partial.source, Some(9));
        assert_eq!(partial.country.as_deref(), Some("A_B"));
        assert!(partial.friend_privacy.is_none());
        record.username = "other".into();
        assert!(contact_profile_extras(&record).is_err());
    }

    #[test]
    fn extracts_contact_profile_extras_and_respects_controlled_flags() {
        let raw = p::message(&[
            p::bytes(1, &p::message(&[p::bytes(1, b"wxid_friend")]).unwrap()),
            p::uint(5, 1),
            p::uint(7, u64::from(u32::MAX)),
            p::uint(8, 0x800000 | 0x1),
            p::bytes(19, "江西".as_bytes()),
            p::bytes(20, "南昌".as_bytes()),
            p::bytes(21, b"000"),
            p::uint(27, 17),
            p::bytes(38, b"CN"),
            p::uint(87, 1_742_774_400),
        ])
        .unwrap();
        let record = ContactRecord {
            username: "wxid_friend".into(),
            nickname: None,
            remark: None,
            alias: None,
            large_avatar_url: None,
            small_avatar_url: None,
            raw,
        };
        let extras = contact_profile_extras(&record).unwrap();
        assert_eq!(extras.sex, Some(1));
        assert_eq!(extras.province.as_deref(), Some("江西"));
        assert_eq!(extras.city.as_deref(), Some("南昌"));
        assert_eq!(extras.country.as_deref(), Some("CN"));
        assert_eq!(extras.signature.as_deref(), Some("000"));
        assert_eq!(extras.source, Some(17));
        assert_eq!(extras.contact_create_time, Some(1_742_774_400));
        assert_eq!(
            extras.friend_privacy,
            Some(ContactPrivacySettings {
                chats_only: true,
                hide_my_posts: false,
                hide_their_posts: false,
            })
        );
    }
}
