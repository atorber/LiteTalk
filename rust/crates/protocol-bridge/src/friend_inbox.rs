//! Verification envelopes are projected separately from chat messages. The
//! original authenticated packet is retained in the app's protected inbox
//! only while it can authorize the exact received request.
use crate::friends::{self, Outcome, Privacy};
use base64::{engine::general_purpose::STANDARD, Engine};
use serde::Deserialize;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::HashSet;
use wechat_protocol::{wire, AcceptContactRequest, AccountState, ContactRequestTarget, ContactRpc, FriendMessage};

const MAX_PACKET: usize = 32 * 1024;
const MAX_PEERS: usize = 512;
const MAX_OPERATIONS: usize = 1024;
const MAX_AGE: u32 = 259_200;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Intent {
    pub(crate) account: String,
    pub(crate) peer: String,
    pub(crate) server_id: String,
    pub(crate) operation: String,
    pub(crate) packet: String,
    pub(crate) privacy: Option<Privacy>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct RejectIntent {
    pub(crate) account: String,
    pub(crate) peer: String,
    pub(crate) server_id: String,
    pub(crate) operation: String,
    pub(crate) packet: String,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct ReplyIntent {
    pub(crate) account: String,
    pub(crate) peer: String,
    pub(crate) server_id: String,
    pub(crate) operation: String,
    pub(crate) packet: String,
    pub(crate) reply_text: String,
}

fn valid_id(id: &str) -> bool {
    id.parse::<u64>()
        .is_ok_and(|n| n > 0 && n.to_string() == id)
}

fn decode_friend_message_relaxed(message: &wire::AddMessage, account: &str) -> Option<FriendMessage> {
    if !matches!(message.message_type, 37 | 65) || message.content.len() > 256 * 1024 {
        return None;
    }
    let xml = std::str::from_utf8(&message.content).ok()?.trim_end_matches('\0');
    let upper = xml.to_ascii_uppercase();
    if upper.contains("<!DOCTYPE") || upper.contains("<!ENTITY") {
        return None;
    }
    let document = roxmltree::Document::parse(xml).ok()?;
    if document.descendants().count() > 4096 {
        return None;
    }
    let root = document.root_element();
    if root.tag_name().name() != "msg" || root.tag_name().namespace().is_some() {
        return None;
    }
    let valid_token = |s: &str, max_len: usize, allow_empty: bool| -> bool {
        if s.is_empty() {
            return allow_empty;
        }
        s.len() <= max_len && !s.chars().any(|c| c.is_control() || c.is_whitespace())
    };
    let operation = root
        .attribute("opcode")
        .and_then(|s| s.trim().parse::<u32>().ok())
        .filter(|&v| v <= 6)
        .unwrap_or(0);
    let username = ["fromusername", "username", "encryptusername"]
        .into_iter()
        .filter_map(|attr| root.attribute(attr).map(str::trim))
        .find(|v| !v.is_empty())
        .map(str::to_owned)
        .or_else(|| {
            (!message.to.is_empty() && message.to != account).then(|| message.to.clone())
        })
        .unwrap_or_default();
    if !valid_token(&username, 512, false) {
        return None;
    }
    let ticket = ["ticket", "antispamticket"]
        .into_iter()
        .filter_map(|attr| root.attribute(attr).map(str::trim))
        .find(|v| !v.is_empty())
        .unwrap_or("")
        .to_owned();
    if !valid_token(&ticket, 65536, true) {
        return None;
    }
    let scene = root
        .attribute("scene")
        .and_then(|s| s.trim().parse::<u32>().ok())
        .unwrap_or(0);
    let encrypted_username = if message.to == account {
        root.attribute("encryptusername").unwrap_or("").trim().to_owned()
    } else {
        String::new()
    };
    let row_username = if message.to == account {
        if username == account && !message.from.is_empty() && message.from != "fmessage" {
            message.from.clone()
        } else {
            username.clone()
        }
    } else {
        message.to.clone()
    };
    if !valid_token(&row_username, 512, false) {
        return None;
    }
    let content = bounded_safe(root.attribute("content"), 4096).unwrap_or_default();
    let server_id = message.server_message_id.clone()?;
    if !valid_id(&server_id) {
        return None;
    }
    let sender = username == account || message.outgoing || message.from == account;
    Some(FriendMessage {
        row_username,
        target: ContactRequestTarget {
            username,
            ticket,
            scene,
        },
        encrypted_username,
        content,
        operation,
        sender,
        server_id,
        timestamp: message.created_at,
        message_type: message.message_type,
    })
}

fn classify(message: &wire::AddMessage, account: &str) -> Option<(FriendMessage, bool, bool, bool)> {
    if !matches!(message.message_type, 37 | 65)
        || (message.to != account && message.from != account)
        || wechat_ext_compat::peer_identity::is_group_or_ambiguous(&message.peer)
    {
        return None;
    }
    let friend = wechat_protocol::decode_friend_message(message, account)
        .ok()
        .flatten()
        .or_else(|| decode_friend_message_relaxed(message, account))?;
    let peer = friends::target_key(&friend.row_username)?;
    if peer == account.to_lowercase() || !valid_id(&friend.server_id) || friend.timestamp == 0 {
        return None;
    }
    let msg_from_me = friend.sender || message.outgoing || message.to != account;
    let request_from_me = if msg_from_me && friend.operation == 6 {
        false
    } else if !msg_from_me && friend.operation == 5 {
        false
    } else if msg_from_me && matches!(friend.operation, 2 | 5) {
        true
    } else if !msg_from_me && friend.operation == 6 {
        true
    } else if !msg_from_me && matches!(message.message_type, 37 | 65) && matches!(friend.operation, 0 | 2) {
        false
    } else {
        msg_from_me
    };
    let incoming = !request_from_me;
    let allow_zero_op =
        friend.operation == 0 && (message.message_type == 65 || friend.row_username.ends_with("@openim"));
    let actionable = incoming
        && !msg_from_me
        && (matches!(friend.operation, 1 | 2 | 5) || allow_zero_op)
        && friend.target.username == friend.row_username
        && !friend.target.ticket.trim().is_empty()
        && !message.raw.is_empty()
        && message.raw.len() <= MAX_PACKET;
    Some((friend, msg_from_me, incoming, actionable))
}

fn safe_text(value: &str) -> String {
    value
        .chars()
        .filter(|c| {
            !c.is_control()
                && !matches!(c,
        '\u{061c}' | '\u{200e}' | '\u{200f}' | '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}')
        })
        .collect()
}

fn bounded_safe(value: Option<&str>, max_bytes: usize) -> Option<String> {
    let cleaned = safe_text(value?).trim().to_owned();
    if cleaned.is_empty() {
        return None;
    }
    if cleaned.len() <= max_bytes {
        return Some(cleaned);
    }
    let mut end = max_bytes;
    while !cleaned.is_char_boundary(end) {
        end -= 1;
    }
    let trimmed = cleaned[..end].trim().to_owned();
    (!trimmed.is_empty()).then_some(trimmed)
}

fn safe_http_url(value: Option<&str>) -> Option<String> {
    let url = bounded_safe(value, 2048)?;
    (url.starts_with("https://") || url.starts_with("http://")).then_some(url)
}

#[derive(Default)]
struct DisplayMeta {
    nickname: Option<String>,
    alias: Option<String>,
    avatar_url: Option<String>,
    big_avatar_url: Option<String>,
    chatroom_username: Option<String>,
    source_username: Option<String>,
    source_nickname: Option<String>,
    sex: Option<u32>,
    region: Option<String>,
    signature: Option<String>,
    suspicious_warning: Option<String>,
    openim_app_id: Option<String>,
    openim_desc_wording_id: Option<String>,
    corp_name: Option<String>,
    openim_verify_status: Option<u32>,
}

fn extract_display_meta(message: &wire::AddMessage) -> DisplayMeta {
    let Ok(xml) = std::str::from_utf8(&message.content) else {
        return DisplayMeta::default();
    };
    let Ok(doc) = roxmltree::Document::parse(xml.trim_end_matches('\0')) else {
        return DisplayMeta::default();
    };
    let root = doc.root_element();
    if root.tag_name().name() != "msg" {
        return DisplayMeta::default();
    }
    let small = safe_http_url(root.attribute("smallheadimgurl"));
    let big = safe_http_url(root.attribute("bigheadimgurl"));
    let avatar_url = small.or_else(|| big.clone());

    let region_parts: Vec<String> = ["country", "province", "city"]
        .into_iter()
        .filter_map(|attr| bounded_safe(root.attribute(attr), 48))
        .collect();
    let region = (!region_parts.is_empty()).then(|| region_parts.join(" "));

    let sex = root
        .attribute("sex")
        .and_then(|s| s.trim().parse::<u32>().ok())
        .filter(|&v| matches!(v, 1 | 2));

    let suspicious_warning = root
        .children()
        .find(|n| {
            n.is_element()
                && n.tag_name().name() == "Antispam"
                && n.attribute("isSuspiciousUser") == Some("1")
        })
        .and_then(|antispam| {
            antispam
                .children()
                .find(|n| n.is_element() && n.tag_name().name() == "safetyWarning")
                .and_then(|w| bounded_safe(w.text(), 512))
                .or_else(|| Some("注意：对方账号存在安全风险提示".to_owned()))
        });

    let openim_verify_status = root
        .attribute("openimverifystatus")
        .and_then(|s| s.trim().parse::<u32>().ok());

    DisplayMeta {
        nickname: bounded_safe(
            root.attribute("fromnickname")
                .or_else(|| root.attribute("nickname")),
            256,
        ),
        alias: bounded_safe(root.attribute("alias"), 128),
        avatar_url,
        big_avatar_url: big,
        chatroom_username: bounded_safe(root.attribute("chatroomusername"), 256),
        source_username: bounded_safe(root.attribute("sourceusername"), 256),
        source_nickname: bounded_safe(root.attribute("sourcenickname"), 256),
        sex,
        region,
        signature: bounded_safe(root.attribute("sign"), 512),
        suspicious_warning,
        openim_app_id: bounded_safe(root.attribute("openimappid"), 128),
        openim_desc_wording_id: bounded_safe(root.attribute("openimdescwordingid"), 128),
        corp_name: bounded_safe(root.attribute("openimdesc"), 128),
        openim_verify_status,
    }
}

pub(crate) fn project(message: &wire::AddMessage, account: &str) -> Option<Value> {
    let (friend, msg_from_me, incoming, actionable) = classify(message, account)?;
    let meta = extract_display_meta(message);
    let mut obj = serde_json::Map::new();
    obj.insert("peer".into(), json!(friend.row_username));
    obj.insert("serverID".into(), json!(friend.server_id));
    obj.insert("timestamp".into(), json!(friend.timestamp));
    obj.insert("greeting".into(), json!(safe_text(&friend.content)));
    obj.insert("incoming".into(), json!(incoming));
    obj.insert("msgFromMe".into(), json!(msg_from_me));
    obj.insert("eligible".into(), json!(actionable));
    obj.insert("sourceHash".into(), json!(format!("{:x}", Sha256::digest(&message.raw))));
    obj.insert("protectedPacket".into(), json!(actionable.then(|| STANDARD.encode(&message.raw))));
    obj.insert("opcode".into(), json!(friend.operation));
    obj.insert("scene".into(), json!(friend.target.scene));
    if let Some(enc) = bounded_safe(Some(&friend.encrypted_username), 512) {
        obj.insert("encryptedUsername".into(), json!(enc));
    }
    if let Some(v) = meta.nickname { obj.insert("nickname".into(), json!(v)); }
    if let Some(v) = meta.alias { obj.insert("alias".into(), json!(v)); }
    if let Some(v) = meta.avatar_url { obj.insert("avatarURL".into(), json!(v)); }
    if let Some(v) = meta.big_avatar_url { obj.insert("bigAvatarURL".into(), json!(v)); }
    if let Some(v) = meta.chatroom_username { obj.insert("chatroomUsername".into(), json!(v)); }
    if let Some(v) = meta.source_username { obj.insert("sourceUsername".into(), json!(v)); }
    if let Some(v) = meta.source_nickname { obj.insert("sourceNickname".into(), json!(v)); }
    if let Some(v) = meta.sex { obj.insert("sex".into(), json!(v)); }
    if let Some(v) = meta.region { obj.insert("region".into(), json!(v)); }
    if let Some(v) = meta.signature { obj.insert("signature".into(), json!(v)); }
    if let Some(v) = meta.suspicious_warning { obj.insert("suspiciousWarning".into(), json!(v)); }
    if let Some(v) = meta.openim_app_id { obj.insert("openIMAppId".into(), json!(v)); }
    if let Some(v) = meta.openim_desc_wording_id { obj.insert("openIMDescWordingId".into(), json!(v)); }
    if let Some(v) = meta.corp_name { obj.insert("corpName".into(), json!(v)); }
    if let Some(v) = meta.openim_verify_status { obj.insert("openIMVerifyStatus".into(), json!(v)); }
    Some(Value::Object(obj))
}

fn decode_actionable_packet(
    account: &str,
    peer: &str,
    server_id: &str,
    packet: &str,
    now: u32,
) -> Option<(FriendMessage, ContactRequestTarget)> {
    if packet.is_empty() || packet.len() > MAX_PACKET.div_ceil(3) * 4 || !valid_id(server_id) {
        return None;
    }
    let raw = STANDARD.decode(packet).ok()?;
    if raw.len() > MAX_PACKET {
        return None;
    }
    let msg = wire::decode_add_message(&raw, account).ok()?;
    let (friend, _, _, actionable) = classify(&msg, account)?;
    let at = friend.timestamp;
    if !actionable
        || friend.server_id != server_id
        || friend.row_username != peer
        || at > now
        || now - at > MAX_AGE
    {
        return None;
    }
    let target = friend.target.clone();
    Some((friend, target))
}

pub(crate) fn packet_target(intent: &Intent, now: u32) -> Option<AcceptContactRequest> {
    let (_, target) = decode_actionable_packet(
        &intent.account,
        &intent.peer,
        &intent.server_id,
        &intent.packet,
        now,
    )?;
    if intent.peer.ends_with("@openim")
        && intent
            .privacy
            .as_ref()
            .and_then(Privacy::settings)
            .is_some_and(|p| p.chats_only || p.hide_my_posts)
    {
        return None;
    }
    Some(AcceptContactRequest {
        target,
        privacy: intent.privacy.as_ref().and_then(Privacy::settings),
    })
}

pub(crate) fn reject_packet_target(intent: &RejectIntent, now: u32) -> Option<ContactRequestTarget> {
    let (_, target) = decode_actionable_packet(
        &intent.account,
        &intent.peer,
        &intent.server_id,
        &intent.packet,
        now,
    )?;
    Some(target)
}

pub(crate) fn reply_packet_target(
    intent: &ReplyIntent,
    now: u32,
) -> Option<(ContactRequestTarget, u32, String)> {
    let reply = safe_text(&intent.reply_text).trim().to_owned();
    if reply.is_empty() || reply.len() > 1024 || intent.peer.ends_with("@openim") {
        return None;
    }
    let (friend, target) = decode_actionable_packet(
        &intent.account,
        &intent.peer,
        &intent.server_id,
        &intent.packet,
        now,
    )?;
    let reply_opcode = if matches!(friend.operation, 1 | 2 | 5) {
        6
    } else {
        5
    };
    Some((target, reply_opcode, reply))
}

fn pb_varint(mut v: u64, out: &mut Vec<u8>) {
    loop {
        let b = (v & 0x7f) as u8;
        v >>= 7;
        if v == 0 {
            out.push(b);
            break;
        }
        out.push(b | 0x80);
    }
}

fn pb_uint(field: u32, v: u64, out: &mut Vec<u8>) {
    pb_varint(((field as u64) << 3) | 0, out);
    pb_varint(v, out);
}

fn pb_bytes(field: u32, data: &[u8], out: &mut Vec<u8>) {
    pb_varint(((field as u64) << 3) | 2, out);
    pb_varint(data.len() as u64, out);
    out.extend_from_slice(data);
}

pub(crate) fn verify_user_rpc(
    state: &AccountState,
    target: &ContactRequestTarget,
    opcode: u32,
    message: &str,
) -> anyhow::Result<ContactRpc> {
    let identity = target
        .username
        .strip_suffix("@stranger")
        .unwrap_or(&target.username);
    anyhow::ensure!(
        !identity.is_empty()
            && !identity.contains('@')
            && !target.username.chars().any(char::is_whitespace),
        "ordinary_contact_required"
    );
    let mut user = Vec::new();
    pb_bytes(1, target.username.as_bytes(), &mut user);
    pb_bytes(if opcode == 2 { 3 } else { 2 }, target.ticket.as_bytes(), &mut user);

    let mut scene_varint = Vec::new();
    pb_varint(target.scene.into(), &mut scene_varint);

    let base = wire::base_request(&state.device, state.uin, 0)?;
    let mut body = Vec::new();
    pb_bytes(1, &base, &mut body);
    pb_uint(2, opcode.into(), &mut body);
    pb_uint(3, 1, &mut body);
    pb_bytes(4, &user, &mut body);
    pb_bytes(5, message.as_bytes(), &mut body);
    pb_uint(6, 1, &mut body);
    pb_bytes(7, &scene_varint, &mut body);

    Ok(ContactRpc {
        cgi: 137,
        path: "/cgi-bin/micromsg-bin/verifyuser".into(),
        body,
    })
}

#[derive(Default)]
pub(crate) struct Attempts {
    peers: HashSet<String>,
    operations: HashSet<String>,
}

impl Attempts {
    pub(crate) fn admit(
        &mut self,
        account: &str,
        intent: &Intent,
        now: u32,
    ) -> Result<(String, AcceptContactRequest), Outcome> {
        if account != intent.account
            || crate::text_send::client_id(intent.operation.as_bytes()) == 0
        {
            return Err(Outcome::NotSubmitted);
        }
        let key = friends::target_key(&intent.peer).ok_or(Outcome::NotSubmitted)?;
        let target = packet_target(intent, now).ok_or(Outcome::NotSubmitted)?;
        if self.peers.contains(&key) || self.operations.contains(&intent.operation) {
            return Err(Outcome::NeedsReview);
        }
        if self.peers.len() >= MAX_PEERS || self.operations.len() >= MAX_OPERATIONS {
            return Err(Outcome::NotSubmitted);
        }
        self.operations.insert(intent.operation.clone());
        self.peers.insert(key.clone());
        Ok((key, target))
    }

    pub(crate) fn admit_reject(
        &mut self,
        account: &str,
        intent: &RejectIntent,
        now: u32,
    ) -> Result<(String, ContactRequestTarget), Outcome> {
        if account != intent.account
            || crate::text_send::client_id(intent.operation.as_bytes()) == 0
        {
            return Err(Outcome::NotSubmitted);
        }
        let key = friends::target_key(&intent.peer).ok_or(Outcome::NotSubmitted)?;
        let target = reject_packet_target(intent, now).ok_or(Outcome::NotSubmitted)?;
        if self.peers.contains(&key) || self.operations.contains(&intent.operation) {
            return Err(Outcome::NeedsReview);
        }
        if self.peers.len() >= MAX_PEERS || self.operations.len() >= MAX_OPERATIONS {
            return Err(Outcome::NotSubmitted);
        }
        self.operations.insert(intent.operation.clone());
        self.peers.insert(key.clone());
        Ok((key, target))
    }

    pub(crate) fn admit_reply(
        &mut self,
        account: &str,
        intent: &ReplyIntent,
        now: u32,
    ) -> Result<(ContactRequestTarget, u32, String), Outcome> {
        if account != intent.account
            || crate::text_send::client_id(intent.operation.as_bytes()) == 0
        {
            return Err(Outcome::NotSubmitted);
        }
        let key = friends::target_key(&intent.peer).ok_or(Outcome::NotSubmitted)?;
        let target = reply_packet_target(intent, now).ok_or(Outcome::NotSubmitted)?;
        if self.peers.contains(&key) || self.operations.contains(&intent.operation) {
            return Err(Outcome::NeedsReview);
        }
        if self.operations.len() >= MAX_OPERATIONS {
            return Err(Outcome::NotSubmitted);
        }
        self.operations.insert(intent.operation.clone());
        Ok(target)
    }

    pub(crate) fn finish(&mut self, key: &str, outcome: Outcome) {
        if matches!(outcome, Outcome::Rejected | Outcome::NotSubmitted) {
            self.peers.remove(key);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn packet(sender: &str, to: &str, who: &str, opcode: u32, at: u32, id: u64) -> Vec<u8> {
        let xml = format!(
            r#"<msg fromusername="{who}" opcode="{opcode}" scene="3" ticket="fixture-private" content="hello"/>"#
        );
        crate::fixture_message_kind(sender, to, &xml, id, at, 37)
    }

    #[test]
    fn incoming_friend_wecom_preserves_target_without_exporting_ticket() {
        let raw = packet("fmessage", "owner", "peer@openim", 2, 100, 42);
        let msg = wire::decode_add_message(&raw, "owner").unwrap();
        let row = project(&msg, "owner").unwrap();
        assert_eq!(row["peer"], "peer@openim");
        assert_eq!(row["eligible"], true);
        assert!(row.get("ticket").is_none());
    }

    #[test]
    fn incoming_friend_rows_do_not_turn_into_conversation_or_expose_a_ticket_field() {
        let accepted = packet("fmessage", crate::DEMO_ACCOUNT, "the_peer", 2, 200, 101);
        let mut message = wire::decode_add_message(&accepted, crate::DEMO_ACCOUNT).unwrap();
        assert!(classify(&message, crate::DEMO_ACCOUNT).is_some());
        for peer in ["room@qy_g", "room@im.chatroom.extra", "@chatroom"] {
            message.peer = peer.into();
            assert!(classify(&message, crate::DEMO_ACCOUNT).is_none());
        }
        let closure = packet("fmessage", crate::DEMO_ACCOUNT, "the_peer", 3, 201, 102);
        let outgoing = packet(
            crate::DEMO_ACCOUNT,
            "the_peer",
            crate::DEMO_ACCOUNT,
            2,
            202,
            103,
        );
        let page = crate::pack_sync(&[(5, accepted), (5, closure), (5, outgoing)], 1, 0).unwrap();
        let projected = crate::decode_page(&page, &[], crate::DEMO_ACCOUNT).unwrap();
        let value: Value = serde_json::from_slice(&projected).unwrap();
        assert_eq!(value["messages"], json!([]));
        assert_eq!(value["deferred"], json!([]));
        assert_eq!(value["friendRequests"].as_array().unwrap().len(), 3);
        let rows = &value["friendRequests"];
        assert_eq!(rows[0]["peer"], "the_peer");
        assert_eq!(rows[0]["eligible"], true);
        assert_eq!(rows[0]["greeting"], "hello");
        assert_eq!(rows[0]["protectedPacket"].as_str().unwrap().len() % 4, 0);
        assert_eq!(rows[1]["protectedPacket"], Value::Null);
        assert_eq!(rows[2]["incoming"], false);
        assert!(!value.to_string().contains("fixture-private"));
    }

    #[test]
    fn incoming_friend_target_checks_scope_and_expiry_before_preserving_ticket() {
        let full = u64::MAX - 15;
        let now = 1_700_000_000;
        let op = "550e8400-e29b-41d4-a716-446655440009";
        let make = |packet| Intent {
            account: "self".into(),
            peer: "peer".into(),
            server_id: full.to_string(),
            operation: op.into(),
            packet: STANDARD.encode(packet),
            privacy: None,
        };
        let good = || make(packet("fmessage", "self", "peer", 2, now, full));
        assert_eq!(
            packet_target(&good(), now).unwrap().target.ticket,
            "fixture-private"
        );
        assert!(packet_target(&good(), now + MAX_AGE).is_some());
        assert!(packet_target(&good(), now + MAX_AGE + 1).is_none());
        assert!(packet_target(&good(), now - 1).is_none());
        assert!(packet_target(
            &Intent {
                peer: "other".into(),
                ..good()
            },
            now
        )
        .is_none());
        assert!(packet_target(
            &Intent {
                account: "other".into(),
                ..good()
            },
            now
        )
        .is_none());
        assert!(packet_target(
            &Intent {
                server_id: (full - 1).to_string(),
                ..good()
            },
            now
        )
        .is_none());
        assert!(packet_target(&make(packet("self", "peer", "self", 2, now, full)), now).is_none());
        assert!(
            packet_target(&make(packet("fmessage", "self", "peer", 3, now, full)), now).is_none()
        );
    }
}
