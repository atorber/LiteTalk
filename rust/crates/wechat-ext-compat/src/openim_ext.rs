//! OpenIM / Enterprise WeChat (`@openim`) detail & resource wording codecs
//! (CGI `881` `/cgi-bin/micromsg-bin/getopenimcontact` and CGI `453` `/cgi-bin/micromsg-bin/getopenimresource`).

use anyhow::{anyhow, ensure, Result};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::borrow::Cow;
use std::collections::HashMap;
use base64::{engine::general_purpose::STANDARD, Engine};
use wechat_ext_rpc::{ExtensionRpcSession, ExtensionService};
use wechat_protocol::{openim, protobuf as p, wire, AccountState, MAX_MESSAGE_BYTES};

use crate::pb_helpers::{
    call_cgi_with_ios_fallback, check_base_response, opt_str, opt_u32, opt_u64, repeated_bytes,
    IOS_CLIENT_VERSION,
};

const MAX_CUSTOM_FIELDS: usize = 16;
const MAX_FIELD_LEN: usize = 256;
const MAX_URL_LEN: usize = 4096;

pub const OPENIM_KEFU_CONTACT_CGI: (u16, &str) = (4010, "/cgi-bin/micromsg-bin/getopenimkefucontact");
pub const OPENIM_CHATROOM_CONTACT_CGI: (u16, &str) = (407, "/cgi-bin/micromsg-bin/getopenimchatroomcontact");
pub const OPENIM_CHATROOM_MEMBER_DETAIL_CGI: (u16, &str) = (942, "/cgi-bin/micromsg-bin/getopenimchatroommemberdetail");
pub const OPENIM_CHATROOM_QRCODE_CGI: (u16, &str) = (890, "/cgi-bin/micromsg-bin/getopenimchatroomqrcode");
pub const OPENIM_CHATROOM_REVOKE_QRCODE_CGI: (u16, &str) = (772, "/cgi-bin/micromsg-bin/revokeopenimchatroomqrcode");
pub const OPENIM_CHATROOM_ADD_MEMBER_CGI: (u16, &str) = (814, "/cgi-bin/micromsg-bin/addopenimchatroommember");
pub const OPENIM_CHATROOM_DEL_MEMBER_CGI: (u16, &str) = (943, "/cgi-bin/micromsg-bin/delopenimchatroommember");
pub const OPENIM_CHATROOM_ADD_ADMIN_CGI: (u16, &str) = (776, "/cgi-bin/micromsg-bin/addopenimchatroomadmin");
pub const OPENIM_CHATROOM_DEL_ADMIN_CGI: (u16, &str) = (3677, "/cgi-bin/micromsg-bin/delopenimchatroomadmin");
pub const OPENIM_CHATROOM_MOD_OWNER_CGI: (u16, &str) = (811, "/cgi-bin/micromsg-bin/modopenimchatroomowner");
pub const OPENIM_CHATROOM_APPROVE_INVITE_CGI: (u16, &str) = (941, "/cgi-bin/micromsg-bin/approveaddopenimchatroommember");
pub const ASSOCIATE_CHATROOM_MANAGE_INFO_CGI: (u16, &str) = (3553, "/cgi-bin/micromsg-bin/getassociatechatroommanageinfo");
pub const UPGRADE_ASSOCIATE_CHATROOM_CGI: (u16, &str) = (3927, "/cgi-bin/micromsg-bin/upgradeassociatechatroom");
pub const UPGRADE_CHATROOM_CGI: (u16, &str) = (482, "/cgi-bin/micromsg-bin/upgradechatroom");
const OPENIM_KEFU_DEFAULT_SCENE: u32 = 13;

fn is_false(v: &bool) -> bool {
    !*v
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct OpenImCustomField {
    pub title: String,
    pub value: String,
    #[serde(default, skip_serializing_if = "is_false")]
    pub is_wording_id: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct OpenImContactDetail {
    pub username: String,
    pub nickname: Option<String>,
    pub remark: Option<String>,
    pub large_avatar_url: Option<String>,
    pub small_avatar_url: Option<String>,
    pub app_id: Option<String>,
    pub desc_wording_id: Option<String>,
    pub sex: Option<u32>,
    pub contact_type: Option<u32>,
    pub ext_flag: Option<u32>,
    pub finder_username: Option<String>,
    pub custom_info: Vec<OpenImCustomField>,
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct OpenImResourceWording {
    pub corp_name: Option<String>,
    pub acct_type_name: Option<String>,
    pub app_wordings: HashMap<String, String>,
    pub wordings: HashMap<String, String>,
}

fn clean_bounded_text(raw: &str, max_len: usize) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > max_len {
        return None;
    }
    if trimmed
        .chars()
        .any(|c| c.is_control() || matches!(c, '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}'))
    {
        return None;
    }
    Some(trimmed.to_owned())
}

fn clean_text(raw: &str) -> Option<String> {
    clean_bounded_text(raw, MAX_FIELD_LEN)
}

fn clean_url(raw: &str) -> Option<String> {
    clean_bounded_text(raw, MAX_URL_LEN)
}

fn extract_detail_value(obj: &serde_json::Map<String, Value>) -> Option<String> {
    if let Some(v) = obj
        .get("desc")
        .or_else(|| obj.get("value"))
        .or_else(|| obj.get("text"))
        .and_then(Value::as_str)
        .and_then(clean_text)
    {
        return Some(v);
    }
    let action_param = obj.get("action_param").and_then(Value::as_str)?;
    let Ok(Value::Object(param)) = serde_json::from_str::<Value>(action_param) else {
        return None;
    };
    param
        .get("tel")
        .or_else(|| param.get("mail_to"))
        .or_else(|| param.get("url"))
        .and_then(Value::as_str)
        .and_then(clean_text)
}

fn parse_custom_info_json(raw: &str) -> Vec<OpenImCustomField> {
    let Ok(Value::Object(root)) = serde_json::from_str::<Value>(raw) else {
        return Vec::new();
    };
    let items = root
        .get("custom_info")
        .or_else(|| root.get("items"))
        .and_then(Value::as_array);
    let Some(items) = items else {
        return Vec::new();
    };
    let mut out = Vec::new();
    for item in items {
        if out.len() >= MAX_CUSTOM_FIELDS {
            break;
        }
        let Some(obj) = item.as_object() else {
            continue;
        };
        let Some(title) = obj
            .get("title")
            .or_else(|| obj.get("key"))
            .and_then(Value::as_str)
            .and_then(clean_text)
        else {
            continue;
        };
        match obj.get("detail") {
            Some(Value::Array(details)) => {
                for detail in details {
                    if out.len() >= MAX_CUSTOM_FIELDS {
                        break;
                    }
                    let Some(d) = detail.as_object() else {
                        continue;
                    };
                    if let Some(value) = extract_detail_value(d) {
                        let is_wording_id = d.get("desc_type").and_then(Value::as_u64) == Some(1);
                        out.push(OpenImCustomField {
                            title: title.clone(),
                            value,
                            is_wording_id,
                        });
                    }
                }
            }
            Some(Value::Object(d)) => {
                if let Some(value) = extract_detail_value(d) {
                    let is_wording_id = d.get("desc_type").and_then(Value::as_u64) == Some(1);
                    out.push(OpenImCustomField {
                        title,
                        value,
                        is_wording_id,
                    });
                }
            }
            _ => {
                if let Some(value) = extract_detail_value(obj) {
                    let is_wording_id = obj.get("desc_type").and_then(Value::as_u64) == Some(1);
                    out.push(OpenImCustomField {
                        title,
                        value,
                        is_wording_id,
                    });
                }
            }
        }
    }
    out
}

/// Decode a standalone `micromsg.OpenIMContact` record.
pub fn decode_openim_contact_record(raw: &[u8]) -> Result<OpenImContactDetail> {
    project_contact(wechat_protocol::openim::decode_contact_record(raw)?)
}

fn project_contact(
    record: wechat_protocol::openim::OpenImContactRecord,
) -> Result<OpenImContactDetail> {
    let username =
        clean_text(&record.username).ok_or_else(|| anyhow!("Missing OpenIM username"))?;
    ensure!(username == record.username, "Invalid OpenIM username");
    let custom_info = record
        .custom_info
        .filter(|ci| ci.detail.len() <= 16 * 1024)
        .map(|ci| parse_custom_info_json(&ci.detail))
        .unwrap_or_default();
    Ok(OpenImContactDetail {
        username,
        nickname: clean_text(&record.nickname),
        contact_type: Some(record.flag),
        ext_flag: Some(record.ext_flag),
        remark: clean_text(&record.remark),
        large_avatar_url: clean_url(&record.large_avatar_url),
        small_avatar_url: clean_url(&record.small_avatar_url),
        app_id: clean_text(&record.app_id),
        sex: Some(record.sex).filter(|v| matches!(v, 1 | 2)),
        desc_wording_id: clean_text(&record.desc_wording_id),
        finder_username: clean_text(&record.finder_username),
        custom_info,
    })
}

pub fn decode_openim_contact_detail(
    raw: &[u8],
    requested_username: &str,
) -> Result<OpenImContactDetail> {
    ensure!(
        raw.len() <= MAX_MESSAGE_BYTES,
        "OpenIM contact response exceeds bound"
    );
    project_contact(wechat_protocol::openim::decode_contact_reply(
        raw,
        requested_username,
    )?)
}

/// Build a `GetOpenIMResourceReq` (CGI 453) request payload.
pub fn encode_openim_resource_request(
    language: &str,
    app_id: &str,
    wording_ids: &[&str],
) -> Result<Vec<u8>> {
    ensure!(!app_id.trim().is_empty(), "OpenIM app_id is empty");
    ensure!(wording_ids.len() <= 16, "Too many OpenIM wordings");
    Ok(wechat_protocol::openim::resource_request(language, app_id, wording_ids)?.body)
}

fn valid_kefu_username(kf_username: &str) -> bool {
    !kf_username.is_empty()
        && kf_username.len() <= MAX_FIELD_LEN
        && kf_username
            .strip_suffix("@kefu.openim")
            .is_some_and(|prefix| !prefix.is_empty() && !prefix.contains('@'))
        && !kf_username
            .chars()
            .any(|c| c.is_control() || c.is_whitespace())
}

/// Build a `GetOpenIMKefuContactReq` (CGI 4010) request payload.
pub fn encode_openim_kefu_contact_request(kf_username: &str, scene: u32) -> Result<Vec<u8>> {
    ensure!(
        valid_kefu_username(kf_username),
        "Invalid OpenIM Kefu username"
    );
    let context = p::message(&[p::bytes(2, kf_username.as_bytes())])?;
    let client_status = p::message(&[p::uint(1, 1)])?;
    p::message(&[
        p::bytes(1, &context),
        p::uint(2, u64::from(scene)),
        p::bytes(3, &client_status),
    ])
}

/// Decode a `GetOpenIMKefuContactResp` (CGI 4010) response payload.
pub fn decode_openim_kefu_contact_detail(
    raw: &[u8],
    requested_username: &str,
) -> Result<OpenImContactDetail> {
    ensure!(
        raw.len() <= MAX_MESSAGE_BYTES,
        "OpenIM Kefu contact response exceeds bound"
    );
    ensure!(
        valid_kefu_username(requested_username),
        "Invalid OpenIM Kefu username"
    );
    let resp = p::decode(raw)?;
    let code = p::base_code(&resp)?;
    ensure!(code == 0, "OpenIM Kefu contact rejected with code {code}");
    let contact_raw = p::optional_data(&resp, 2)?
        .ok_or_else(|| anyhow!("Missing OpenIMKefuContact payload"))?;
    let fields = p::decode(contact_raw)?;
    let str_field = |num: u32, max: usize| -> Result<Option<String>> {
        match p::optional_data(&fields, num)? {
            Some(bytes) => {
                let text = std::str::from_utf8(bytes)
                    .map_err(|_| anyhow!("Invalid UTF-8 in OpenIMKefuContact field {num}"))?;
                Ok(clean_bounded_text(text, max))
            }
            None => Ok(None),
        }
    };
    let username = str_field(1, MAX_FIELD_LEN)?
        .ok_or_else(|| anyhow!("Missing OpenIM Kefu username"))?;
    ensure!(
        username == requested_username,
        "OpenIM Kefu contact identity mismatch"
    );
    let custom_info = match p::optional_data(&fields, 10)? {
        Some(raw_info) => {
            let info_fields = p::decode(raw_info)?;
            p::optional_data(&info_fields, 2)?
                .filter(|bytes| bytes.len() <= 16 * 1024)
                .and_then(|bytes| std::str::from_utf8(bytes).ok())
                .map(parse_custom_info_json)
                .unwrap_or_default()
        }
        None => Vec::new(),
    };
    Ok(OpenImContactDetail {
        username,
        nickname: str_field(2, MAX_FIELD_LEN)?,
        remark: None,
        large_avatar_url: str_field(3, MAX_URL_LEN)?,
        small_avatar_url: str_field(4, MAX_URL_LEN)?,
        app_id: str_field(11, MAX_FIELD_LEN)?,
        desc_wording_id: str_field(7, MAX_FIELD_LEN)?,
        sex: None,
        contact_type: None,
        ext_flag: None,
        finder_username: str_field(13, MAX_FIELD_LEN)?,
        custom_info,
    })
}

/// Fetch an OpenIM customer-service contact via CGI `4010` `/cgi-bin/micromsg-bin/getopenimkefucontact`.
pub async fn fetch_openim_kefu_contact_guarded<F>(
    rpc: &ExtensionRpcSession,
    kf_username: &str,
    before_submit: F,
) -> Result<OpenImContactDetail>
where
    F: FnOnce() -> Result<()>,
{
    let req = encode_openim_kefu_contact_request(kf_username, OPENIM_KEFU_DEFAULT_SCENE)?;
    let expected = kf_username.to_owned();
    rpc.call_cgi_guarded(
        move |_state| {
            Ok((
                OPENIM_KEFU_CONTACT_CGI.0,
                Cow::Borrowed(OPENIM_KEFU_CONTACT_CGI.1),
                req,
            ))
        },
        move |_, reply| decode_openim_kefu_contact_detail(reply, &expected),
        before_submit,
    )
    .await
}

fn is_http_url(value: &str) -> bool {
    value.starts_with("http://") || value.starts_with("https://")
}

/// Decode a `GetOpenIMResourceResp` (CGI 453) response payload.
pub fn decode_openim_resource_response(raw: &[u8]) -> Result<OpenImResourceWording> {
    ensure!(
        raw.len() <= MAX_MESSAGE_BYTES,
        "OpenIM resource response exceeds bound"
    );
    let resource = openim::decode_resource(raw)?;
    // Only the label selection and display sanitization are iOS policy.
    let clean = |entry: openim::OpenImResourceEntry| {
        Some((clean_text(&entry.key)?, clean_text(&entry.value)?))
    };
    let mut app_wordings = HashMap::new();
    let mut fallback = None;
    for (key, value) in resource
        .app
        .into_iter()
        .flat_map(|a| a.wordings)
        .filter_map(clean)
    {
        if fallback.is_none() && !key.starts_with("openim_") && !is_http_url(&value) {
            fallback = Some(value.clone());
        }
        app_wordings.insert(key, value);
    }
    let corp_name = app_wordings.get("corp").cloned().or(fallback);
    let mut acct_type_name = None;
    for (key, value) in resource
        .account_type
        .into_iter()
        .flat_map(|a| a.wordings)
        .filter_map(clean)
    {
        if key == "openim_acct_type_title" {
            acct_type_name = Some(value);
            break;
        }
        if acct_type_name.is_none() && !is_http_url(&value) {
            acct_type_name = Some(value);
        }
    }
    let wordings = resource
        .wordings
        .into_iter()
        .filter_map(|w| Some((clean_text(&w.id)?, clean_text(&w.text)?)))
        .collect();

    Ok(OpenImResourceWording {
        corp_name,
        acct_type_name,
        app_wordings,
        wordings,
    })
}

/// Fetch OpenIM resource wordings via CGI 453 `/cgi-bin/micromsg-bin/getopenimresource`.
pub async fn fetch_openim_resource_wordings_guarded<F>(
    rpc: &ExtensionRpcSession,
    app_id: &str,
    wording_ids: &[&str],
    before_submit: F,
) -> Result<OpenImResourceWording>
where
    F: FnOnce() -> Result<()>,
{
    let mut unique_ids = Vec::new();
    for id in wording_ids {
        let trimmed = id.trim();
        if !trimmed.is_empty() && !unique_ids.contains(&trimmed) {
            unique_ids.push(trimmed);
            if unique_ids.len() >= 16 {
                break;
            }
        }
    }
    let req = encode_openim_resource_request("zh_CN", app_id, &unique_ids)?;
    rpc.call_cgi_guarded(
        move |_state| {
            Ok((
                openim::RESOURCE_CGI.0,
                Cow::Borrowed(openim::RESOURCE_CGI.1),
                req,
            ))
        },
        |_, reply| decode_openim_resource_response(reply),
        before_submit,
    )
    .await
}

/// Fetch OpenIM enterprise/organization name via CGI 453 `/cgi-bin/micromsg-bin/getopenimresource`.
pub async fn fetch_openim_corp_name_guarded<F>(
    rpc: &ExtensionRpcSession,
    app_id: &str,
    desc_wording_id: Option<&str>,
    before_submit: F,
) -> Result<Option<String>>
where
    F: FnOnce() -> Result<()>,
{
    let trimmed_id = desc_wording_id.map(str::trim).filter(|s| !s.is_empty());
    let wording_ids: Vec<&str> = trimmed_id.into_iter().collect();
    let parsed =
        fetch_openim_resource_wordings_guarded(rpc, app_id, &wording_ids, before_submit).await?;
    Ok(trimmed_id
        .and_then(|id| parsed.wordings.get(id).cloned())
        .or(parsed.corp_name))
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct OpenImSyncPage {
    pub contacts: Vec<OpenImContactDetail>,
    pub rooms: Vec<openim::OpenImChatroomRecord>,
    pub refresh: std::collections::BTreeSet<String>,
    pub deleted: Vec<String>,
    pub next_cursor: Vec<u8>,
    pub has_more: bool,
}

/// Decode an `OpenIMSyncResponse` (CGI `810`).
pub fn decode_openim_sync_response(raw: &[u8]) -> Result<OpenImSyncPage> {
    ensure!(
        raw.len() <= MAX_MESSAGE_BYTES,
        "OpenIM sync response exceeds bound"
    );
    let reply = wechat_protocol::openim::decode_sync(raw)?;
    // CGI 810 is one request per selector, not a reliable-sync drain.
    project_commands(reply.commands, reply.sync_key, reply.continue_flag != 0)
}

fn project_commands(
    commands: Vec<wire::SyncCommand>,
    next_cursor: Vec<u8>,
    has_more: bool,
) -> Result<OpenImSyncPage> {
    let mut page = OpenImSyncPage {
        next_cursor,
        has_more,
        ..Default::default()
    };
    let mut rooms = std::collections::BTreeMap::new();
    // Both CGIs can change the same user more than once in a single page.
    let mut changes = std::collections::BTreeMap::new();
    use openim::OpenImCommand;
    for command in commands {
        // Some iOS pages wrap a contact in one additional length-checked buffer.
        // Retry the entire decoder (not just protobuf framing) for both 400 and 402.
        let decoded = openim::decode_command(&command).or_else(|error| {
            if !matches!(
                command.id,
                openim::MOD_CONTACT_COMMAND
                    | openim::DEL_CONTACT_COMMAND
                    | openim::MOD_CHATROOM_COMMAND
                    | openim::REFRESH_COMMAND
            ) {
                return Err(error);
            }
            let Ok(payload) = p::unbuffer(&command.payload) else {
                return Err(error);
            };
            openim::decode_command(&wire::SyncCommand {
                id: command.id,
                payload,
            })
        })?;
        match decoded {
            Some(OpenImCommand::ModContact(record)) if record.username.ends_with("@openim") => {
                let contact = project_contact(*record)?;
                page.refresh.remove(&contact.username);
                changes.insert(contact.username.clone(), Some(contact));
            }
            Some(OpenImCommand::DelContact(id)) if id.ends_with("@openim") => {
                ensure!(
                    clean_text(&id).as_deref() == Some(id.as_str()),
                    "Invalid OpenIM identity"
                );
                page.refresh.remove(&id);
                changes.insert(id, None);
            }
            Some(OpenImCommand::ModChatroom(room)) => {
                page.refresh.remove(&room.username);
                rooms.insert(room.username.clone(), room);
            }
            Some(OpenImCommand::Refresh(id))
                if id.ends_with("@openim") || id.ends_with("@im.chatroom") =>
            {
                ensure!(
                    clean_text(&id).as_deref() == Some(&id),
                    "Invalid OpenIM lookup"
                );
                page.refresh.insert(id);
            }
            _ => {}
        }
    }
    page.rooms = rooms.into_values().collect();
    for (user, change) in changes {
        match change {
            Some(contact) => page.contacts.push(contact),
            None => page.deleted.push(user),
        }
    }
    Ok(page)
}

impl OpenImSyncPage {
    pub fn merge_into(
        &mut self,
        contacts: &mut std::collections::BTreeMap<String, OpenImContactDetail>,
        deleted: &mut std::collections::HashSet<String>,
    ) {
        for user in self.deleted.drain(..) {
            contacts.remove(&user);
            deleted.insert(user);
        }
        for detail in self.contacts.drain(..) {
            deleted.remove(&detail.username);
            contacts.insert(detail.username.clone(), detail);
        }
    }
}

/// Sync one page of OpenIM contacts via CGI `810` `/cgi-bin/micromsg-bin/openimsync`.
pub async fn sync_openim_contacts_guarded<F>(
    rpc: &ExtensionRpcSession,
    cursor: &[u8],
    before_submit: F,
) -> Result<OpenImSyncPage>
where
    F: FnOnce() -> Result<()>,
{
    let request = wechat_protocol::openim::sync_request(&rpc.export_account_state()?, cursor)?;
    let raw = rpc
        .run_guarded(before_submit, |client| async move {
            client.contact_rpc_raw(&request).await
        })
        .await?;
    decode_openim_sync_response(&raw)
}

/// Build a `ReliableSyncRequest` for CGI `15031` `/cgi-bin/micromsg-bin/openimcontactsync`.
pub fn encode_openim_contact_sync_request(
    state: &AccountState,
    cursor: &[u8],
    message_cursor: &[u8],
    continuation: bool,
) -> Result<Vec<u8>> {
    use wechat_protocol::openim::{contact_sync_request, ContactSyncScene};
    let scene = if continuation {
        ContactSyncScene::Continuation
    } else {
        ContactSyncScene::Login
    };
    let request = contact_sync_request(state, scene, 0, cursor, message_cursor)?
        .ok_or_else(|| anyhow::anyhow!("Missing OpenIM sync context"))?;
    Ok(request.body)
}

pub fn decode_openim_contact_sync_response(raw: &[u8]) -> Result<OpenImSyncPage> {
    ensure!(
        raw.len() <= MAX_MESSAGE_BYTES,
        "OpenIM contact sync response exceeds bound"
    );
    let reply = wechat_protocol::openim::decode_contact_sync(raw)?;
    // The upstream decoder returns no commands on reset and retains its buffer.
    let has_more = reply.has_more();
    project_commands(reply.commands, reply.buffer, has_more)
}

/// Sync one page of OpenIM contacts via CGI `15031` `/cgi-bin/micromsg-bin/openimcontactsync`.
pub async fn sync_openim_contact_stream_guarded<F>(
    rpc: &ExtensionRpcSession,
    cursor: &[u8],
    message_cursor: &[u8],
    continuation: bool,
    notify: Option<u32>,
    before_submit: F,
) -> Result<OpenImSyncPage>
where
    F: FnOnce() -> Result<()>,
{
    use wechat_protocol::openim::{contact_sync_request, ContactSyncScene};
    let scene = if continuation {
        ContactSyncScene::Continuation
    } else if notify.is_some() {
        ContactSyncScene::Notified
    } else {
        ContactSyncScene::Login
    };
    let request = contact_sync_request(
        &rpc.export_account_state()?,
        scene,
        u64::from(notify.unwrap_or_default()),
        cursor,
        message_cursor,
    )?
    .ok_or_else(|| anyhow!("Missing OpenIM sync context"))?;
    let raw = rpc
        .run_guarded(before_submit, |client| async move {
            client.contact_rpc_raw(&request).await
        })
        .await?;
    decode_openim_contact_sync_response(&raw)
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct OpenImChatRoomMemberSummary {
    pub username: String,
    pub nickname: String,
    pub display_name: String,
    pub big_head_img_url: Option<String>,
    pub small_head_img_url: Option<String>,
    pub member_flag: u32,
    pub app_id: Option<String>,
    pub desc_wording_id: Option<String>,
    pub inviter_username: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "camelCase")]
pub struct OpenImChatRoomActionReply {
    pub ok: bool,
    pub room: String,
    pub op: String,
    pub topic: Option<String>,
    pub owner: Option<String>,
    pub announcement: Option<String>,
    pub announcement_editor: Option<String>,
    pub announcement_publish_time: Option<u32>,
    pub chatroom_max_count: Option<u32>,
    pub ext_flag: Option<u64>,
    pub app_id: Option<String>,
    pub members: Vec<OpenImChatRoomMemberSummary>,
    pub qrcode_base64: Option<String>,
    pub footer_wording: Option<String>,
    pub popup_wording: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub upgrade_ticket: Option<String>,
}

fn validate_any_chatroom(room: &str) -> Result<String> {
    let trimmed = room.trim();
    ensure!(
        (trimmed.ends_with("@im.chatroom") || trimmed.ends_with("@chatroom"))
            && trimmed.len() <= 128
            && !trimmed.chars().any(char::is_control),
        "invalid_chatroom"
    );
    Ok(trimmed.to_owned())
}

fn validate_openim_room(room: &str) -> Result<String> {
    let trimmed = room.trim();
    ensure!(
        trimmed.ends_with("@im.chatroom")
            && trimmed.len() <= 128
            && !trimmed.chars().any(char::is_control),
        "invalid_openim_chatroom"
    );
    Ok(trimmed.to_owned())
}

fn decode_openim_member_list(member_data_bytes: &[u8]) -> Result<Vec<OpenImChatRoomMemberSummary>> {
    let mdf = p::decode(member_data_bytes)?;
    let mut members = Vec::new();
    for entry in repeated_bytes(&mdf, 1) {
        let mf = p::decode(entry)?;
        let Some(username) = opt_str(&mf, 1)? else { continue };
        members.push(OpenImChatRoomMemberSummary {
            username,
            nickname: opt_str(&mf, 2)?.unwrap_or_default(),
            display_name: opt_str(&mf, 3)?.unwrap_or_default(),
            big_head_img_url: opt_str(&mf, 4)?,
            small_head_img_url: opt_str(&mf, 5)?,
            member_flag: opt_u32(&mf, 6)?.unwrap_or(0),
            app_id: opt_str(&mf, 7)?,
            desc_wording_id: opt_str(&mf, 8)?,
            inviter_username: opt_str(&mf, 9)?,
        });
    }
    Ok(members)
}

pub fn decode_openim_chatroom_contact_resp(raw: &[u8], room: &str) -> Result<OpenImChatRoomActionReply> {
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "openim_chatroom_too_large");
    let f = p::decode(raw)?;
    check_base_response(ExtensionService::GroupAdvanced, &f)?;
    let mut out = OpenImChatRoomActionReply {
        ok: true,
        room: room.to_owned(),
        op: "detail".to_owned(),
        ..Default::default()
    };
    if let Some(contact_bytes) = p::optional_data(&f, 2)? {
        let cf = p::decode(contact_bytes)?;
        out.app_id = opt_str(&cf, 10)?;
        if let Some(cr_bytes) = p::optional_data(&cf, 3)? {
            let cr = p::decode(cr_bytes)?;
            out.owner = opt_str(&cr, 1)?;
            out.topic = opt_str(&cr, 5)?;
            out.announcement = opt_str(&cr, 8)?;
            out.announcement_editor = opt_str(&cr, 9)?;
            out.announcement_publish_time = opt_u32(&cr, 10)?;
            out.chatroom_max_count = opt_u32(&cr, 11)?;
            out.ext_flag = opt_u64(&cr, 12)?;
        }
        if let Some(md_bytes) = p::optional_data(&cf, 5)? {
            out.members = decode_openim_member_list(md_bytes)?;
        }
    }
    Ok(out)
}

pub fn decode_openim_chatroom_member_detail_resp(raw: &[u8]) -> Result<Vec<OpenImChatRoomMemberSummary>> {
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "openim_chatroom_members_too_large");
    let f = p::decode(raw)?;
    check_base_response(ExtensionService::GroupAdvanced, &f)?;
    if let Some(md_bytes) = p::optional_data(&f, 3)? {
        decode_openim_member_list(md_bytes)
    } else {
        Ok(Vec::new())
    }
}

pub fn decode_openim_chatroom_qrcode_resp(raw: &[u8], room: &str) -> Result<OpenImChatRoomActionReply> {
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "openim_chatroom_qr_too_large");
    let f = p::decode(raw)?;
    check_base_response(ExtensionService::GroupAdvanced, &f)?;
    let qr_bytes = p::optional_data(&f, 2)?.unwrap_or(&[]);
    let qrcode_base64 = (!qr_bytes.is_empty()).then(|| STANDARD.encode(qr_bytes));
    Ok(OpenImChatRoomActionReply {
        ok: true,
        room: room.to_owned(),
        op: "qrcode".to_owned(),
        qrcode_base64,
        footer_wording: opt_str(&f, 3)?,
        ..Default::default()
    })
}

pub async fn openim_chatroom_action_guarded<F: Fn() -> Result<()>>(
    rpc: &ExtensionRpcSession,
    op: &str,
    room: &str,
    members: &[String],
    desc_or_qrcode: Option<&str>,
    inviter: Option<&str>,
    ticket: Option<&str>,
    before_submit: F,
) -> Result<OpenImChatRoomActionReply> {
    let op_s = op.trim().to_owned();
    let room_s = if matches!(op_s.as_str(), "upgrade_info" | "upgrade_openim") {
        validate_any_chatroom(room)?
    } else {
        validate_openim_room(room)?
    };
    let clean_members: Vec<String> = members
        .iter()
        .map(|s| s.trim().to_owned())
        .filter(|s| !s.is_empty() && s.len() <= 128)
        .collect();

    match op_s.as_str() {
        "detail" => {
            let r1 = room_s.clone();
            let mut reply = call_cgi_with_ios_fallback(
                rpc,
                move |_, _| {
                    let req = p::message(&[p::bytes(1, r1.as_bytes())])?;
                    Ok((
                        OPENIM_CHATROOM_CONTACT_CGI.0,
                        Cow::Borrowed(OPENIM_CHATROOM_CONTACT_CGI.1),
                        req,
                    ))
                },
                move |_, raw| decode_openim_chatroom_contact_resp(raw, &room_s),
                &before_submit,
            )
            .await?;

            // Enrich full member list via CGI 942
            let r2 = reply.room.clone();
            if let Ok(detailed_members) = call_cgi_with_ios_fallback(
                rpc,
                move |_, _| {
                    let req = p::message(&[p::bytes(1, r2.as_bytes()), p::uint(2, 0)])?;
                    Ok((
                        OPENIM_CHATROOM_MEMBER_DETAIL_CGI.0,
                        Cow::Borrowed(OPENIM_CHATROOM_MEMBER_DETAIL_CGI.1),
                        req,
                    ))
                },
                |_, raw| decode_openim_chatroom_member_detail_resp(raw),
                &before_submit,
            )
            .await
            {
                if !detailed_members.is_empty() {
                    reply.members = detailed_members;
                }
            }
            Ok(reply)
        }
        "qrcode" => {
            let r1 = room_s.clone();
            call_cgi_with_ios_fallback(
                rpc,
                move |_, _| {
                    let req = p::message(&[p::bytes(1, r1.as_bytes())])?;
                    Ok((
                        OPENIM_CHATROOM_QRCODE_CGI.0,
                        Cow::Borrowed(OPENIM_CHATROOM_QRCODE_CGI.1),
                        req,
                    ))
                },
                move |_, raw| decode_openim_chatroom_qrcode_resp(raw, &room_s),
                before_submit,
            )
            .await
        }
        "revoke_qrcode" => {
            let qr = desc_or_qrcode.map(str::trim).unwrap_or("").to_owned();
            ensure!(!qr.is_empty() && qr.len() <= 2048, "missing_qrcode_to_revoke");
            let r1 = room_s.clone();
            let req = p::message(&[p::bytes(1, r1.as_bytes()), p::bytes(2, qr.as_bytes())])?;
            rpc.call_cgi_guarded_with_client_version(
                Some(IOS_CLIENT_VERSION),
                move |_| Ok((OPENIM_CHATROOM_REVOKE_QRCODE_CGI.0, Cow::Borrowed(OPENIM_CHATROOM_REVOKE_QRCODE_CGI.1), req.clone())),
                |_, raw| {
                    let f = p::decode(raw)?;
                    check_base_response(ExtensionService::GroupAdvanced, &f)?;
                    Ok(OpenImChatRoomActionReply { ok: true, room: room_s.clone(), op: "revoke_qrcode".to_owned(), ..Default::default() })
                },
                before_submit,
            )
            .await
        }
        "add_members" => {
            ensure!(!clean_members.is_empty(), "missing_members");
            let desc = desc_or_qrcode.map(str::trim).unwrap_or("").to_owned();
            let mut fields = vec![p::bytes(1, room_s.as_bytes())];
            for m in &clean_members {
                let mi = p::message(&[p::bytes(1, m.as_bytes())])?;
                fields.push(p::bytes(2, &mi));
            }
            if !desc.is_empty() {
                fields.push(p::bytes(3, desc.as_bytes()));
            }
            let req = p::message(&fields)?;
            rpc.call_cgi_guarded_with_client_version(
                Some(IOS_CLIENT_VERSION),
                move |_| Ok((OPENIM_CHATROOM_ADD_MEMBER_CGI.0, Cow::Borrowed(OPENIM_CHATROOM_ADD_MEMBER_CGI.1), req.clone())),
                |_, raw| {
                    let f = p::decode(raw)?;
                    check_base_response(ExtensionService::GroupAdvanced, &f)?;
                    Ok(OpenImChatRoomActionReply {
                        ok: true,
                        room: room_s.clone(),
                        op: "add_members".to_owned(),
                        popup_wording: opt_str(&f, 3)?,
                        ..Default::default()
                    })
                },
                before_submit,
            )
            .await
        }
        "del_members" => {
            ensure!(!clean_members.is_empty(), "missing_members");
            let mut fields = vec![p::bytes(1, room_s.as_bytes())];
            for m in &clean_members {
                let mi = p::message(&[p::bytes(1, m.as_bytes())])?;
                fields.push(p::bytes(2, &mi));
            }
            let req = p::message(&fields)?;
            rpc.call_cgi_guarded_with_client_version(
                Some(IOS_CLIENT_VERSION),
                move |_| Ok((OPENIM_CHATROOM_DEL_MEMBER_CGI.0, Cow::Borrowed(OPENIM_CHATROOM_DEL_MEMBER_CGI.1), req.clone())),
                |_, raw| {
                    let f = p::decode(raw)?;
                    check_base_response(ExtensionService::GroupAdvanced, &f)?;
                    Ok(OpenImChatRoomActionReply { ok: true, room: room_s.clone(), op: "del_members".to_owned(), ..Default::default() })
                },
                before_submit,
            )
            .await
        }
        "add_admin" | "del_admin" => {
            ensure!(!clean_members.is_empty(), "missing_admin_members");
            let mut fields = vec![p::bytes(1, room_s.as_bytes())];
            for m in &clean_members {
                fields.push(p::bytes(2, m.as_bytes()));
            }
            let req = p::message(&fields)?;
            let (cgi, path) = if op_s == "add_admin" {
                OPENIM_CHATROOM_ADD_ADMIN_CGI
            } else {
                OPENIM_CHATROOM_DEL_ADMIN_CGI
            };
            rpc.call_cgi_guarded_with_client_version(
                Some(IOS_CLIENT_VERSION),
                move |_| Ok((cgi, Cow::Borrowed(path), req.clone())),
                |_, raw| {
                    let f = p::decode(raw)?;
                    check_base_response(ExtensionService::GroupAdvanced, &f)?;
                    Ok(OpenImChatRoomActionReply { ok: true, room: room_s.clone(), op: op_s.clone(), ..Default::default() })
                },
                before_submit,
            )
            .await
        }
        "transfer_owner" => {
            let new_owner = clean_members.first().ok_or_else(|| anyhow!("missing_new_owner"))?;
            let owner_in = p::message(&[p::bytes(1, new_owner.as_bytes())])?;
            let req = p::message(&[p::bytes(1, room_s.as_bytes()), p::bytes(2, &owner_in)])?;
            rpc.call_cgi_guarded_with_client_version(
                Some(IOS_CLIENT_VERSION),
                move |_| Ok((OPENIM_CHATROOM_MOD_OWNER_CGI.0, Cow::Borrowed(OPENIM_CHATROOM_MOD_OWNER_CGI.1), req.clone())),
                |_, raw| {
                    let f = p::decode(raw)?;
                    check_base_response(ExtensionService::GroupAdvanced, &f)?;
                    Ok(OpenImChatRoomActionReply { ok: true, room: room_s.clone(), op: "transfer_owner".to_owned(), ..Default::default() })
                },
                before_submit,
            )
            .await
        }
        "approve_invite" => {
            let inv = inviter.map(str::trim).filter(|s| !s.is_empty()).ok_or_else(|| anyhow!("missing_inviter"))?;
            let tkt = ticket.map(str::trim).filter(|s| !s.is_empty()).ok_or_else(|| anyhow!("missing_ticket"))?;
            ensure!(!clean_members.is_empty(), "missing_invited_members");
            let inv_msg = p::message(&[p::bytes(1, inv.as_bytes())])?;
            let mut fields = vec![p::bytes(1, room_s.as_bytes()), p::bytes(2, &inv_msg)];
            for m in &clean_members {
                let mi = p::message(&[p::bytes(1, m.as_bytes())])?;
                fields.push(p::bytes(3, &mi));
            }
            fields.push(p::bytes(4, tkt.as_bytes()));
            let req = p::message(&fields)?;
            rpc.call_cgi_guarded_with_client_version(
                Some(IOS_CLIENT_VERSION),
                move |_| Ok((OPENIM_CHATROOM_APPROVE_INVITE_CGI.0, Cow::Borrowed(OPENIM_CHATROOM_APPROVE_INVITE_CGI.1), req.clone())),
                |_, raw| {
                    let f = p::decode(raw)?;
                    check_base_response(ExtensionService::GroupAdvanced, &f)?;
                    Ok(OpenImChatRoomActionReply { ok: true, room: room_s.clone(), op: "approve_invite".to_owned(), ..Default::default() })
                },
                before_submit,
            )
            .await
        }
        "upgrade_info" => {
            let r1 = room_s.clone();
            let req = p::message(&[p::bytes(1, r1.as_bytes()), p::uint(2, 1)])?;
            call_cgi_with_ios_fallback(
                rpc,
                move |_, _| Ok((ASSOCIATE_CHATROOM_MANAGE_INFO_CGI.0, Cow::Borrowed(ASSOCIATE_CHATROOM_MANAGE_INFO_CGI.1), req.clone())),
                move |_, raw| {
                    let f = p::decode(raw)?;
                    check_base_response(ExtensionService::GroupAdvanced, &f)?;
                    let tkt = opt_str(&f, 2)?.or(opt_str(&f, 3)?);
                    let wording = opt_str(&f, 4)?.or(opt_str(&f, 5)?);
                    Ok(OpenImChatRoomActionReply {
                        ok: true,
                        room: room_s.clone(),
                        op: "upgrade_info".to_owned(),
                        popup_wording: wording,
                        upgrade_ticket: tkt,
                        ..Default::default()
                    })
                },
                before_submit,
            )
            .await
        }
        "upgrade_openim" => {
            let tkt = ticket.map(str::trim).unwrap_or("").to_owned();
            let mut fields = vec![p::bytes(1, room_s.as_bytes())];
            if !tkt.is_empty() {
                fields.push(p::bytes(2, tkt.as_bytes()));
            }
            fields.push(p::uint(3, 1));
            let req = p::message(&fields)?;
            let r1 = room_s.clone();
            let assoc_res = call_cgi_with_ios_fallback(
                rpc,
                move |_, _| Ok((UPGRADE_ASSOCIATE_CHATROOM_CGI.0, Cow::Borrowed(UPGRADE_ASSOCIATE_CHATROOM_CGI.1), req.clone())),
                move |_, raw| {
                    let f = p::decode(raw)?;
                    check_base_response(ExtensionService::GroupAdvanced, &f)?;
                    Ok(OpenImChatRoomActionReply {
                        ok: true,
                        room: r1.clone(),
                        op: "upgrade_openim".to_owned(),
                        popup_wording: opt_str(&f, 2)?,
                        ..Default::default()
                    })
                },
                &before_submit,
            )
            .await;
            if let Ok(reply) = assoc_res {
                return Ok(reply);
            }
            let r2 = room_s.clone();
            call_cgi_with_ios_fallback(
                rpc,
                move |state, ios| {
                    let req_up = p::message(&[
                        p::bytes(1, &crate::pb_helpers::base_req_for(state, ios)?),
                        p::bytes(2, r2.as_bytes()),
                    ])?;
                    Ok((UPGRADE_CHATROOM_CGI.0, Cow::Borrowed(UPGRADE_CHATROOM_CGI.1), req_up))
                },
                move |_, raw| {
                    let f = p::decode(raw)?;
                    check_base_response(ExtensionService::GroupAdvanced, &f)?;
                    Ok(OpenImChatRoomActionReply {
                        ok: true,
                        room: room_s.clone(),
                        op: "upgrade_openim".to_owned(),
                        popup_wording: opt_str(&f, 3)?,
                        ..Default::default()
                    })
                },
                before_submit,
            )
            .await
        }
        _ => anyhow::bail!("unsupported_openim_chatroom_op"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn decodes_openim_contact_detail_and_custom_info() {
        let custom_json =
            r#"{"items":[{"title":"部门","desc":"财务部"},{"title":"职位","desc":"总监"}]}"#
                .as_bytes();
        let custom_msg = p::message(&[p::uint(1, 1), p::bytes(2, custom_json)]).unwrap();
        let contact = p::message(&[
            p::bytes(1, b"78813001@openim"),
            p::bytes(2, "张三".as_bytes()),
            p::uint(3, 0),
            p::bytes(4, "张总".as_bytes()),
            p::bytes(5, b"https://wx.qlogo.cn/big"),
            p::bytes(6, b"https://wx.qlogo.cn/small"),
            p::bytes(12, &custom_msg),
            p::bytes(14, b"3552365301"),
            p::uint(15, 1),
            p::bytes(16, b"wording_1"),
            p::bytes(17, b"v2_finder"),
        ])
        .unwrap();
        let resp = p::message(&[p::uint(1, 0), p::bytes(2, &contact)]).unwrap();

        let detail = decode_openim_contact_detail(&resp, "78813001@openim").unwrap();
        assert_eq!(detail.username, "78813001@openim");
        assert_eq!(detail.nickname.as_deref(), Some("张三"));
        assert_eq!(detail.remark.as_deref(), Some("张总"));
        assert_eq!(detail.app_id.as_deref(), Some("3552365301"));
        assert_eq!(detail.sex, Some(1));
        assert_eq!(detail.desc_wording_id.as_deref(), Some("wording_1"));
        assert_eq!(detail.custom_info.len(), 2);
        assert_eq!(detail.custom_info[0].title, "部门");
        assert_eq!(detail.custom_info[0].value, "财务部");
    }

    #[test]
    fn encodes_and_decodes_openim_resource_wording() {
        let req = encode_openim_resource_request("zh_CN", "3552365301", &["w_1"]).unwrap();
        let req_fields = p::decode(&req).unwrap();
        assert_eq!(
            p::optional_data(&req_fields, 1).unwrap(),
            Some(b"zh_CN".as_slice())
        );
        assert_eq!(
            p::optional_data(&req_fields, 2).unwrap(),
            Some(b"3552365301".as_slice())
        );

        let base_ok = p::message(&[p::uint(1, 0)]).unwrap();
        let app_wording =
            p::message(&[p::bytes(1, b"corp"), p::bytes(2, "华服科技".as_bytes())]).unwrap();
        let app_res = p::message(&[p::uint(1, 0), p::bytes(2, &app_wording)]).unwrap();
        let item_wording =
            p::message(&[p::bytes(1, b"w_1"), p::bytes(2, "华服集团".as_bytes())]).unwrap();
        let resp = p::message(&[
            p::bytes(1, &base_ok),
            p::bytes(2, &app_res),
            p::bytes(4, &item_wording),
        ])
        .unwrap();

        let decoded = decode_openim_resource_response(&resp).unwrap();
        assert_eq!(decoded.corp_name.as_deref(), Some("华服科技"));
        assert_eq!(
            decoded.wordings.get("w_1").map(String::as_str),
            Some("华服集团")
        );
    }

    #[test]
    fn wrapped_delete_and_malformed_contact_commands() {
        let command = |payload| wire::SyncCommand {
            id: openim::DEL_CONTACT_COMMAND,
            payload,
        };
        let wrapped = p::buffer(&p::bytes(1, b"fixture@openim"));
        let page = project_commands(vec![command(wrapped)], vec![1], true).unwrap();
        assert_eq!(page.deleted, ["fixture@openim"]);
        assert!(project_commands(vec![command(vec![255])], vec![1], true).is_err());
        assert!(project_commands(vec![command(p::bytes(1, b"@openim"))], vec![], false).is_err());
        let raw = p::message(&[
            p::bytes(1, &p::uint(1, 0)),
            p::bytes(2, &p::bytes(2, &[255])),
        ])
        .unwrap();
        assert!(decode_openim_resource_response(&raw).is_err());
    }

    #[test]
    fn openim_final_command_wins_for_both_sync_formats() {
        let user = "fixture@openim";
        let contact = p::bytes(1, user.as_bytes());
        for reliable in [true, false] {
            let cmd = |kind| {
                let data = if reliable {
                    contact.clone()
                } else {
                    p::buffer(&contact)
                };
                p::message(&[p::uint(1, kind), p::bytes(2, &data)]).unwrap()
            };
            let mut contacts = std::collections::BTreeMap::new();
            let mut deleted = std::collections::HashSet::new();
            for (first, last) in [(400, 402), (402, 400), (400, 402)] {
                let base = p::bytes(1, &p::uint(1, 0));
                let mut page = if reliable {
                    decode_openim_contact_sync_response(
                        &p::message(&[
                            base,
                            p::uint(2, 1),
                            p::bytes(3, b"key"),
                            p::bytes(4, &cmd(first)),
                            p::bytes(4, &cmd(last)),
                        ])
                        .unwrap(),
                    )
                    .unwrap()
                } else {
                    let list = p::message(&[
                        p::uint(1, 2),
                        p::bytes(2, &cmd(first)),
                        p::bytes(2, &cmd(last)),
                    ])
                    .unwrap();
                    decode_openim_sync_response(
                        &p::message(&[
                            base,
                            p::bytes(2, &list),
                            p::uint(3, 1),
                            p::bytes(4, &p::buffer(b"\x08\x01\x12\x04\x08\x01\x10\x02")),
                        ])
                        .unwrap(),
                    )
                    .unwrap()
                };
                page.merge_into(&mut contacts, &mut deleted);
                assert_eq!(contacts.contains_key(user), last == 400);
                assert_eq!(deleted.contains(user), last == 402);
            }
        }
    }

    #[test]
    fn rooms_and_refreshes_obey_command_order() {
        let group = b"g@im.chatroom";
        let room = wire::SyncCommand {
            id: 403,
            payload: p::message(&[
                p::bytes(1, group),
                p::bytes(3, &p::bytes(5, b"group")),
                p::uint(8, 1),
            ])
            .unwrap(),
        };
        let hint = |id: &[u8]| wire::SyncCommand {
            id: 404,
            payload: p::bytes(1, id),
        };
        let page = project_commands(
            vec![
                hint(group),
                room.clone(),
                hint(b"x@openim"),
                hint(b"x@openim"),
            ],
            vec![],
            false,
        )
        .unwrap();
        assert_eq!(page.rooms[0].nickname, "group");
        assert_eq!(page.rooms[0].local_type(), 1);
        assert_eq!(
            page.refresh.into_iter().collect::<Vec<_>>(),
            vec!["x@openim"]
        );
        let after = project_commands(vec![room, hint(group)], vec![], false).unwrap();
        assert!(after.refresh.contains("g@im.chatroom"));
    }

    #[test]
    fn encodes_and_decodes_openim_sync_response() {
        let base_ok = p::message(&[p::uint(1, 0)]).unwrap();
        let contact = p::message(&[
            p::bytes(1, b"78813001@openim"),
            p::bytes(2, "企微联系人".as_bytes()),
            p::bytes(14, b"3552365301"),
        ])
        .unwrap();
        let del = p::message(&[p::bytes(1, b"78813002@openim")]).unwrap();
        let cmd1 = p::message(&[p::uint(1, 400), p::bytes(2, &p::buffer(&contact))]).unwrap();
        let cmd2 = p::message(&[p::uint(1, 402), p::bytes(2, &p::buffer(&del))]).unwrap();
        let cmd_list =
            p::message(&[p::uint(1, 2), p::bytes(2, &cmd1), p::bytes(2, &cmd2)]).unwrap();
        let resp = p::message(&[
            p::bytes(1, &base_ok),
            p::bytes(2, &cmd_list),
            p::uint(3, 1),
            p::bytes(4, &p::buffer(b"\x08\x01\x12\x04\x08\x01\x10\x02")),
        ])
        .unwrap();

        let page = decode_openim_sync_response(&resp).unwrap();
        assert!(page.has_more);
        assert_eq!(page.next_cursor, b"\x08\x01\x12\x04\x08\x01\x10\x02");
        assert_eq!(page.contacts.len(), 1);
        assert_eq!(page.contacts[0].username, "78813001@openim");
        assert_eq!(page.contacts[0].nickname.as_deref(), Some("企微联系人"));
        assert_eq!(page.deleted, vec!["78813002@openim".to_owned()]);
    }

    #[test]
    fn encodes_and_decodes_openim_contact_sync_stream() {
        let state = AccountState {
            schema: 1,
            device: wechat_protocol::DeviceProfile::generate("iPad".into()).unwrap(),
            uin: 12345,
            own_username: "wxid_test".into(),
            cookie: Vec::new(),
            session_key: vec![0x11; 16],
            request_key: Vec::new(),
            response_key: Vec::new(),
            auto_auth_key: Vec::new(),
            key_info: Vec::new(),
            database_password: Vec::new(),
            auth_snapshot: Default::default(),
            long_host: "long.weixin.qq.com".into(),
            short_host: "short.weixin.qq.com".into(),
        };
        let req = encode_openim_contact_sync_request(&state, b"cur_a", b"msg_k", true).unwrap();
        let req_fields = p::decode(&req).unwrap();
        assert_eq!(p::scalar(&req_fields, 2).unwrap(), 4);
        assert_eq!(p::scalar(&req_fields, 3).unwrap(), 0);
        assert_eq!(
            p::optional_data(&req_fields, 4).unwrap(),
            Some(b"cur_a".as_slice())
        );
        assert_eq!(
            p::optional_data(&req_fields, 5).unwrap(),
            Some(b"msg_k".as_slice())
        );

        let base_ok = p::message(&[p::uint(1, 0)]).unwrap();
        let contact = p::message(&[
            p::bytes(1, b"78813009@openim"),
            p::bytes(2, "企微同事".as_bytes()),
            p::bytes(14, b"3552365301"),
        ])
        .unwrap();
        let del = p::message(&[p::bytes(1, b"78813010@openim")]).unwrap();
        let item1 = p::message(&[p::uint(1, 400), p::bytes(2, &contact)]).unwrap();
        let item2 = p::message(&[p::uint(1, 402), p::bytes(2, &del)]).unwrap();
        let resp = p::message(&[
            p::bytes(1, &base_ok),
            p::uint(2, 1),
            p::bytes(3, b"next_reliable"),
            p::bytes(4, &item1),
            p::bytes(4, &item2),
        ])
        .unwrap();

        let page = decode_openim_contact_sync_response(&resp).unwrap();
        assert!(page.has_more);
        assert_eq!(page.next_cursor, b"next_reliable");
        assert_eq!(page.contacts.len(), 1);
        assert_eq!(page.contacts[0].username, "78813009@openim");
        assert_eq!(page.contacts[0].nickname.as_deref(), Some("企微同事"));
        assert_eq!(page.deleted, vec!["78813010@openim".to_owned()]);
    }

    #[test]
    fn decodes_large_custom_info_json_and_buffered_15031_items() {
        let padding = "x".repeat(220);
        let custom_json = format!(
            r#"{{"items":[{{"title":"部门","desc":"研发部-{padding}"}},{{"title":"职务","desc":"工程师"}}]}}"#
        );
        assert!(custom_json.len() > 256);
        let contact = p::message(&[
            p::bytes(1, b"78813088@openim"),
            p::bytes(2, "企微测试".as_bytes()),
            p::bytes(
                12,
                &p::message(&[p::uint(1, 1), p::bytes(2, custom_json.as_bytes())]).unwrap(),
            ),
        ])
        .unwrap();
        let buffered_contact = p::buffer(&contact);
        let item = p::message(&[p::uint(1, 400), p::bytes(2, &buffered_contact)]).unwrap();
        let resp = p::message(&[
            p::bytes(1, &p::message(&[p::uint(1, 0)]).unwrap()),
            p::bytes(4, &item),
        ])
        .unwrap();

        let page = decode_openim_contact_sync_response(&resp).unwrap();
        assert_eq!(page.contacts.len(), 1);
        assert_eq!(page.contacts[0].username, "78813088@openim");
        assert_eq!(page.contacts[0].custom_info.len(), 2);
        assert_eq!(page.contacts[0].custom_info[0].title, "部门");
        assert_eq!(page.contacts[0].custom_info[1].value, "工程师");
    }

    #[test]
    fn decodes_repeated_app_and_acct_resource_wordings() {
        let base_ok = p::message(&[p::uint(1, 0)]).unwrap();
        let w_icon = p::message(&[
            p::bytes(1, b"openim_desc_icon"),
            p::bytes(2, b"https://example.invalid/icon.png"),
        ])
        .unwrap();
        let w_intro = p::message(&[
            p::bytes(1, b"openim_intro_desc"),
            p::bytes(2, "企业微信用户".as_bytes()),
        ])
        .unwrap();
        let app_res =
            p::message(&[p::uint(1, 1), p::bytes(2, &w_icon), p::bytes(2, &w_intro)]).unwrap();

        let acct_title = p::message(&[
            p::bytes(1, b"openim_acct_type_title"),
            p::bytes(2, "企业微信".as_bytes()),
        ])
        .unwrap();
        let acct_icon = p::message(&[
            p::bytes(1, b"openim_acct_type_icon"),
            p::bytes(2, b"https://example.invalid/acct.png"),
        ])
        .unwrap();
        let acct_res = p::message(&[
            p::bytes(1, b"wework"),
            p::bytes(2, &acct_title),
            p::bytes(2, &acct_icon),
        ])
        .unwrap();

        let w_corp =
            p::message(&[p::bytes(1, b"100001"), p::bytes(2, "皮埃西".as_bytes())]).unwrap();
        let w_dept =
            p::message(&[p::bytes(1, b"100002"), p::bytes(2, "研发部".as_bytes())]).unwrap();

        let resp = p::message(&[
            p::bytes(1, &base_ok),
            p::bytes(2, &app_res),
            p::bytes(3, &acct_res),
            p::bytes(4, &w_corp),
            p::bytes(4, &w_dept),
        ])
        .unwrap();

        let decoded = decode_openim_resource_response(&resp).unwrap();
        assert_eq!(decoded.corp_name, None);
        assert_eq!(decoded.acct_type_name.as_deref(), Some("企业微信"));
        assert_eq!(
            decoded.wordings.get("100001").map(String::as_str),
            Some("皮埃西")
        );
        assert_eq!(
            decoded.wordings.get("100002").map(String::as_str),
            Some("研发部")
        );
        assert_eq!(
            decoded
                .app_wordings
                .get("openim_desc_icon")
                .map(String::as_str),
            Some("https://example.invalid/icon.png")
        );
    }

    #[test]
    fn decodes_nested_wechat_custom_info_detail_json() {
        let custom_json = r#"{"custom_info":[{"title":"实名","detail":[{"desc":"武灵显","desc_type":0,"icon":"https://example.invalid/icon.png","action":0}]},{"title":"部门","detail":[{"desc":"w_dept_1","desc_type":1}]}]}"#;
        let custom_msg = p::message(&[p::uint(1, 0), p::bytes(2, custom_json.as_bytes())]).unwrap();
        let contact = p::message(&[
            p::bytes(1, b"78813001@openim"),
            p::bytes(2, "武灵显".as_bytes()),
            p::bytes(12, &custom_msg),
            p::bytes(14, b"3552365301"),
            p::uint(15, 2),
            p::bytes(16, b"100001"),
        ])
        .unwrap();

        let detail = decode_openim_contact_record(&contact).unwrap();
        assert_eq!(detail.sex, Some(2));
        assert_eq!(detail.desc_wording_id.as_deref(), Some("100001"));
        assert_eq!(detail.custom_info.len(), 2);
        assert_eq!(detail.custom_info[0].title, "实名");
        assert_eq!(detail.custom_info[0].value, "武灵显");
        assert!(!detail.custom_info[0].is_wording_id);
        assert_eq!(detail.custom_info[1].title, "部门");
        assert_eq!(detail.custom_info[1].value, "w_dept_1");
        assert!(detail.custom_info[1].is_wording_id);
    }

    #[test]
    fn encodes_and_decodes_openim_kefu_contact() {
        let kf_user = "25984990263409911@kefu.openim";
        let req = encode_openim_kefu_contact_request(kf_user, OPENIM_KEFU_DEFAULT_SCENE).unwrap();
        let req_fields = p::decode(&req).unwrap();
        let ctx_fields = p::decode(p::optional_data(&req_fields, 1).unwrap().unwrap()).unwrap();
        assert_eq!(
            p::optional_data(&ctx_fields, 2).unwrap().unwrap(),
            kf_user.as_bytes()
        );
        assert!(matches!(
            p::optional(&req_fields, 2).unwrap(),
            Some(&p::Value::Varint(13))
        ));
        let status_fields = p::decode(p::optional_data(&req_fields, 3).unwrap().unwrap()).unwrap();
        assert!(matches!(
            p::optional(&status_fields, 1).unwrap(),
            Some(&p::Value::Varint(1))
        ));

        assert!(encode_openim_kefu_contact_request("bad@openim", 13).is_err());
        assert!(encode_openim_kefu_contact_request("@kefu.openim", 13).is_err());

        let long_avatar = format!("https://wework.qpic.cn/wwpic3az/{}/0", "a".repeat(280));
        let custom_json = r#"{"custom_info":[{"title":"服务","detail":[{"desc":"在线客服","desc_type":0}]}]}"#;
        let custom_msg = p::message(&[p::uint(1, 1), p::bytes(2, custom_json.as_bytes())]).unwrap();
        let kefu_contact = p::message(&[
            p::bytes(1, kf_user.as_bytes()),
            p::bytes(2, "牧通人才网客服".as_bytes()),
            p::bytes(3, long_avatar.as_bytes()),
            p::bytes(4, b"https://wework.qpic.cn/small"),
            p::bytes(7, b"100001"),
            p::bytes(10, &custom_msg),
            p::bytes(11, b"3552365301"),
            p::bytes(13, b"v2_finder_kefu"),
        ])
        .unwrap();
        let base_ok = p::message(&[p::uint(1, 0)]).unwrap();
        let resp = p::message(&[p::bytes(1, &base_ok), p::bytes(2, &kefu_contact)]).unwrap();

        let detail = decode_openim_kefu_contact_detail(&resp, kf_user).unwrap();
        assert_eq!(detail.username, kf_user);
        assert_eq!(detail.nickname.as_deref(), Some("牧通人才网客服"));
        assert_eq!(detail.large_avatar_url.as_deref(), Some(long_avatar.as_str()));
        assert_eq!(
            detail.small_avatar_url.as_deref(),
            Some("https://wework.qpic.cn/small")
        );
        assert_eq!(detail.desc_wording_id.as_deref(), Some("100001"));
        assert_eq!(detail.app_id.as_deref(), Some("3552365301"));
        assert_eq!(detail.finder_username.as_deref(), Some("v2_finder_kefu"));
        assert_eq!(detail.custom_info.len(), 1);
        assert_eq!(detail.custom_info[0].title, "服务");
        assert_eq!(detail.custom_info[0].value, "在线客服");

        assert!(decode_openim_kefu_contact_detail(&resp, "other@kefu.openim").is_err());
    }

    #[test]
    fn decodes_openim_chatroom_contact_members_and_qr() {
        let base_ok = p::message(&[p::int32(1, 0)]).unwrap();
        let member = p::message(&[
            p::bytes(1, b"wxid_member1"),
            p::bytes(2, "张三".as_bytes()),
            p::bytes(3, "群昵称张三".as_bytes()),
            p::bytes(6, b"\x01".as_slice()), // wait varint:
        ])
        .unwrap();
        let _ = member;
        let member_ok = p::message(&[
            p::bytes(1, b"wxid_member1"),
            p::bytes(2, "张三".as_bytes()),
            p::bytes(3, "群昵称张三".as_bytes()),
            p::uint(6, 1),
            p::bytes(7, b"app_corp_1"),
            p::bytes(9, b"wxid_inviter"),
        ])
        .unwrap();
        let member_data = p::message(&[p::bytes(1, &member_ok), p::uint(2, 0)]).unwrap();
        let cr_data = p::message(&[
            p::bytes(1, b"wxid_owner"),
            p::bytes(5, "企微外部协作群".as_bytes()),
            p::bytes(8, "禁止外传".as_bytes()),
            p::uint(11, 500),
        ])
        .unwrap();
        let contact = p::message(&[
            p::bytes(1, b"123@im.chatroom"),
            p::bytes(3, &cr_data),
            p::bytes(5, &member_data),
            p::bytes(10, b"app_corp_1"),
        ])
        .unwrap();
        let resp = p::message(&[p::bytes(1, &base_ok), p::bytes(2, &contact)]).unwrap();
        let dec = decode_openim_chatroom_contact_resp(&resp, "123@im.chatroom").unwrap();
        assert_eq!(dec.topic.as_deref(), Some("企微外部协作群"));
        assert_eq!(dec.owner.as_deref(), Some("wxid_owner"));
        assert_eq!(dec.announcement.as_deref(), Some("禁止外传"));
        assert_eq!(dec.members.len(), 1);
        assert_eq!(dec.members[0].display_name, "群昵称张三");
        assert!(validate_openim_room("123@chatroom").is_err());

        let qr_resp = p::message(&[
            p::bytes(1, &base_ok),
            p::bytes(2, b"PNG_BYTES"),
            p::bytes(3, "7天内有效".as_bytes()),
        ])
        .unwrap();
        let qr_dec = decode_openim_chatroom_qrcode_resp(&qr_resp, "123@im.chatroom").unwrap();
        assert!(qr_dec.qrcode_base64.is_some());
        assert_eq!(qr_dec.footer_wording.as_deref(), Some("7天内有效"));
    }
}
