//! Advanced group management: pinned messages, admins, owner transfer, and invite verification.

use anyhow::{ensure, Result};
use serde::{Deserialize, Serialize};
use std::borrow::Cow;
use wechat_ext_rpc::{ExtensionRpcSession, ExtensionService};
use wechat_protocol::{protobuf as p, AccountState, MAX_MESSAGE_BYTES};

use crate::pb_helpers::{
    base_req, base_req_for, build_oplog_request, call_cgi_ios_first, call_cgi_with_ios_fallback,
    check_base_response, decode_oplog_response_checked, opt_bytes, opt_str, opt_u32, opt_u64,
    repeated_bytes,
};

pub const CHATROOM_INFO_DETAIL_CGI: u16 = 223;
pub const CHATROOM_INFO_DETAIL_PATH: &str = "/cgi-bin/micromsg-bin/getchatroominfodetail";

pub const CHATROOM_TOP_MSG_CGI: u16 = 11965;
pub const CHATROOM_TOP_MSG_PATH: &str = "/cgi-bin/micromsg-bin/chatroomtopmsg";
pub const CHATROOM_TOP_MSG_DETAIL_CGI: u16 = 5168;
pub const CHATROOM_TOP_MSG_DETAIL_PATH: &str = "/cgi-bin/micromsg-bin/chatroomtopmsggetdetail";
pub const ADD_CHATROOM_ADMIN_CGI: u16 = 889;
pub const ADD_CHATROOM_ADMIN_PATH: &str = "/cgi-bin/micromsg-bin/addchatroomadmin";
pub const DEL_CHATROOM_ADMIN_CGI: u16 = 259;
pub const DEL_CHATROOM_ADMIN_PATH: &str = "/cgi-bin/micromsg-bin/delchatroomadmin";
pub const TRANSFER_CHATROOM_OWNER_CGI: u16 = 990;
pub const TRANSFER_CHATROOM_OWNER_PATH: &str = "/cgi-bin/micromsg-bin/transferchatroomowner";
pub const OPLOG_CGI: u16 = 681;
pub const OPLOG_PATH: &str = "/cgi-bin/micromsg-bin/oplog";
pub const MOD_CHATROOM_ACCESS_VERIFY_CMD_ID: u32 = 66;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct ChatRoomTopMsgSummary {
    pub top_id: u32,
    pub new_msg_id: u64,
    pub msg_type: u32,
    pub summary: String,
    pub sender: String,
    pub create_time: u32,
    #[serde(default)]
    pub op_user_name: String,
    #[serde(default)]
    pub client_buf_base64: Option<String>,
}

fn validate_room(room: &str) -> Result<&str> {
    let trimmed = room.trim();
    ensure!(
        trimmed.ends_with("@chatroom") && trimmed.len() > 9 && trimmed.len() <= 128,
        "invalid_chatroom_id"
    );
    Ok(trimmed)
}

#[allow(clippy::too_many_arguments)]
pub fn encode_chatroom_top_msg(
    state: &AccountState,
    room: &str,
    pin: bool,
    new_msg_id: u64,
    msg_type: u32,
    summary: &str,
    sender: &str,
    create_time: u32,
    msg_str_id: &str,
) -> Result<Vec<u8>> {
    encode_chatroom_top_msg_with_buf(
        state, room, pin, new_msg_id, msg_type, summary, sender, create_time, msg_str_id, None, false,
    )
}

#[allow(clippy::too_many_arguments)]
pub fn encode_chatroom_top_msg_with_buf(
    state: &AccountState,
    room: &str,
    pin: bool,
    new_msg_id: u64,
    msg_type: u32,
    summary: &str,
    sender: &str,
    create_time: u32,
    msg_str_id: &str,
    client_buf: Option<&[u8]>,
    ios: bool,
) -> Result<Vec<u8>> {
    let room = validate_room(room)?;
    let mut fields = vec![
        p::bytes(1, &base_req_for(state, ios)?),
        p::bytes(2, room.as_bytes()),
        p::uint(3, if pin { 1 } else { 2 }),
        p::uint(4, new_msg_id),
        p::uint(5, u64::from(msg_type)),
        p::bytes(6, summary.trim().as_bytes()),
        p::bytes(7, sender.trim().as_bytes()),
        p::bytes(8, &p::buffer(client_buf.unwrap_or(&[]))),
        p::uint(9, u64::from(create_time)),
    ];
    if !msg_str_id.trim().is_empty() {
        fields.push(p::bytes(10, msg_str_id.trim().as_bytes()));
    }
    p::message(&fields)
}

pub fn decode_chatroom_top_msg(raw: &[u8]) -> Result<u32> {
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "top_msg_response_too_large");
    let f = p::decode(raw)?;
    check_base_response(ExtensionService::GroupAdvanced, &f)?;
    Ok(opt_u32(&f, 2)?.unwrap_or(0))
}

pub fn encode_chatroom_top_msg_detail_with_base(
    state: &AccountState,
    room: &str,
    top_ids: &[u32],
    ios: bool,
) -> Result<Vec<u8>> {
    let room = validate_room(room)?;
    let mut fields = vec![p::bytes(1, &base_req_for(state, ios)?), p::bytes(2, room.as_bytes())];
    for id in top_ids.iter().take(20) {
        fields.push(p::uint(3, u64::from(*id)));
    }
    p::message(&fields)
}

pub fn encode_chatroom_top_msg_detail(state: &AccountState, room: &str, top_ids: &[u32]) -> Result<Vec<u8>> {
    encode_chatroom_top_msg_detail_with_base(state, room, top_ids, false)
}

fn push_top_msg_item(out: &mut Vec<ChatRoomTopMsgSummary>, tf: &[p::Field]) -> Result<()> {
    use base64::{engine::general_purpose::STANDARD, Engine};
    let top_id = opt_u32(tf, 1)?.unwrap_or(0);
    let op_user = opt_str(tf, 2)?.unwrap_or_default();
    let new_msg_id = opt_u64(tf, 3)?.unwrap_or(0);
    let msg_type = opt_u32(tf, 4)?.unwrap_or(1);
    let summary = opt_str(tf, 5)?.unwrap_or_default();
    let msg_user = opt_str(tf, 6)?.filter(|s| !s.is_empty()).unwrap_or_else(|| op_user.clone());
    let client_buf_base64 = opt_bytes(tf, 7)
        .ok()
        .flatten()
        .and_then(|b| p::decode(b).ok().and_then(|f| opt_bytes(&f, 1).ok().flatten().map(|x| x.to_vec())).or_else(|| Some(b.to_vec())))
        .filter(|b| !b.is_empty())
        .map(|b| STANDARD.encode(b));
    if top_id != 0 || !summary.is_empty() {
        out.push(ChatRoomTopMsgSummary {
            top_id,
            new_msg_id,
            msg_type,
            summary,
            sender: msg_user,
            create_time: 0,
            op_user_name: op_user,
            client_buf_base64,
        });
    }
    Ok(())
}

fn decode_top_msg_info(blob: &[u8], out: &mut Vec<ChatRoomTopMsgSummary>) {
    if let Ok(outer) = p::decode(blob) {
        let nested = repeated_bytes(&outer, 1);
        if !nested.is_empty() {
            for item_bytes in nested {
                if let Ok(tf) = p::decode(item_bytes) {
                    let _ = push_top_msg_item(out, &tf);
                }
            }
        } else if opt_u32(&outer, 1).ok().flatten().is_some() {
            let _ = push_top_msg_item(out, &outer);
        }
    }
}

pub fn decode_chatroom_top_msg_detail(raw: &[u8]) -> Result<Vec<ChatRoomTopMsgSummary>> {
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "top_msg_detail_too_large");
    let f = p::decode(raw)?;
    check_base_response(ExtensionService::GroupAdvanced, &f)?;
    let mut out = Vec::new();
    for blob in repeated_bytes(&f, 2) {
        decode_top_msg_info(blob, &mut out);
    }
    Ok(out)
}

/// `GetChatRoomInfoDetailResponse` tag 14 = `TopMsgInfo`.
pub fn decode_chatroom_info_detail_top_msgs(raw: &[u8]) -> Result<Vec<ChatRoomTopMsgSummary>> {
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "top_msg_detail_too_large");
    let f = p::decode(raw)?;
    check_base_response(ExtensionService::GroupAdvanced, &f)?;
    let mut out = Vec::new();
    for blob in repeated_bytes(&f, 14) {
        decode_top_msg_info(blob, &mut out);
    }
    Ok(out)
}

pub fn encode_chatroom_admin_op(state: &AccountState, room: &str, usernames: &[String]) -> Result<Vec<u8>> {
    let room = validate_room(room)?;
    ensure!(!usernames.is_empty() && usernames.len() <= 20, "invalid_admin_list");
    let mut fields = vec![p::bytes(1, &base_req(state)?), p::bytes(2, room.as_bytes())];
    for user in usernames {
        wechat_protocol::ordinary_identity(user)?;
        fields.push(p::bytes(3, user.as_bytes()));
    }
    p::message(&fields)
}

pub fn encode_transfer_owner(state: &AccountState, room: &str, new_owner: &str) -> Result<Vec<u8>> {
    let room = validate_room(room)?;
    wechat_protocol::ordinary_identity(new_owner)?;
    p::message(&[
        p::bytes(1, &base_req(state)?),
        p::bytes(2, room.as_bytes()),
        p::bytes(3, new_owner.as_bytes()),
    ])
}

pub fn encode_mod_chatroom_access_verify(room: &str, require_approval: bool) -> Result<Vec<u8>> {
    let room = validate_room(room)?;
    let item = p::message(&[
        p::bytes(1, room.as_bytes()),
        p::uint(2, if require_approval { 2 } else { 0 }),
        p::uint(3, if require_approval { 1 } else { 0 }),
    ])?;
    build_oplog_request(MOD_CHATROOM_ACCESS_VERIFY_CMD_ID, &item)
}

#[allow(clippy::too_many_arguments)]
pub async fn set_chatroom_top_msg_guarded<F: Fn() -> Result<()>>(
    rpc: &ExtensionRpcSession,
    room: &str,
    pin: bool,
    new_msg_id: u64,
    msg_type: u32,
    summary: &str,
    sender: &str,
    create_time: u32,
    msg_str_id: &str,
    client_buf: Option<&[u8]>,
    before_submit: F,
) -> Result<u32> {
    let room_s = room.to_owned();
    let summary_s = summary.to_owned();
    let sender_s = sender.to_owned();
    let msg_str_s = msg_str_id.to_owned();
    let buf_s = client_buf.map(|b| b.to_vec());
    call_cgi_ios_first(
        rpc,
        |state, ios| {
            Ok((
                CHATROOM_TOP_MSG_CGI,
                Cow::Borrowed(CHATROOM_TOP_MSG_PATH),
                encode_chatroom_top_msg_with_buf(
                    state,
                    &room_s,
                    pin,
                    new_msg_id,
                    msg_type,
                    &summary_s,
                    &sender_s,
                    create_time,
                    &msg_str_s,
                    buf_s.as_deref(),
                    ios,
                )?,
            ))
        },
        |_, raw| decode_chatroom_top_msg(raw),
        before_submit,
    )
    .await
}

pub async fn fetch_chatroom_top_msg_detail_guarded<F: Fn() -> Result<()>>(
    rpc: &ExtensionRpcSession,
    room: &str,
    top_ids: &[u32],
    before_submit: F,
) -> Result<Vec<ChatRoomTopMsgSummary>> {
    if top_ids.is_empty() {
        // Real top ids are server-assigned; read them from GetChatRoomInfoDetail (tag 14).
        let room_s = room.to_owned();
        let items = call_cgi_ios_first(
            rpc,
            |state, ios| {
                let r = validate_room(&room_s)?;
                Ok((
                    CHATROOM_INFO_DETAIL_CGI,
                    Cow::Borrowed(CHATROOM_INFO_DETAIL_PATH),
                    p::message(&[p::bytes(1, &base_req_for(state, ios)?), p::bytes(2, r.as_bytes())])?,
                ))
            },
            |_, raw| decode_chatroom_info_detail_top_msgs(raw),
            before_submit,
        )
        .await?;
        return Ok(items);
    }
    let room_s = room.to_owned();
    let ids = top_ids.to_vec();
    call_cgi_with_ios_fallback(
        rpc,
        |state, ios| {
            Ok((
                CHATROOM_TOP_MSG_DETAIL_CGI,
                Cow::Borrowed(CHATROOM_TOP_MSG_DETAIL_PATH),
                encode_chatroom_top_msg_detail_with_base(state, &room_s, &ids, ios)?,
            ))
        },
        |_, raw| decode_chatroom_top_msg_detail(raw),
        before_submit,
    )
    .await
}

pub async fn set_chatroom_admin_guarded<F: FnOnce() -> Result<()>>(
    rpc: &ExtensionRpcSession,
    room: &str,
    usernames: &[String],
    add: bool,
    before_submit: F,
) -> Result<()> {
    let room_s = room.to_owned();
    let users = usernames.to_vec();
    let (cgi, path) = if add {
        (ADD_CHATROOM_ADMIN_CGI, ADD_CHATROOM_ADMIN_PATH)
    } else {
        (DEL_CHATROOM_ADMIN_CGI, DEL_CHATROOM_ADMIN_PATH)
    };
    rpc.call_cgi_guarded(
        |state| Ok((cgi, Cow::Borrowed(path), encode_chatroom_admin_op(state, &room_s, &users)?)),
        |_, raw| {
            let f = p::decode(raw)?;
            check_base_response(ExtensionService::GroupAdvanced, &f)
        },
        before_submit,
    )
    .await
}

pub async fn transfer_chatroom_owner_guarded<F: FnOnce() -> Result<()>>(
    rpc: &ExtensionRpcSession,
    room: &str,
    new_owner: &str,
    before_submit: F,
) -> Result<()> {
    let room_s = room.to_owned();
    let owner_s = new_owner.to_owned();
    rpc.call_cgi_guarded(
        |state| {
            Ok((
                TRANSFER_CHATROOM_OWNER_CGI,
                Cow::Borrowed(TRANSFER_CHATROOM_OWNER_PATH),
                encode_transfer_owner(state, &room_s, &owner_s)?,
            ))
        },
        |_, raw| {
            let f = p::decode(raw)?;
            check_base_response(ExtensionService::GroupAdvanced, &f)
        },
        before_submit,
    )
    .await
}

pub async fn set_chatroom_access_verify_guarded<F: FnOnce() -> Result<()>>(
    rpc: &ExtensionRpcSession,
    room: &str,
    require_approval: bool,
    before_submit: F,
) -> Result<()> {
    let body = encode_mod_chatroom_access_verify(room, require_approval)?;
    rpc.call_cgi_guarded(
        |_| Ok((OPLOG_CGI, Cow::Borrowed(OPLOG_PATH), body)),
        |_, raw| decode_oplog_response_checked(ExtensionService::GroupAdvanced, raw),
        before_submit,
    )
    .await
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn encodes_group_advanced_requests() {
        let state = crate::pb_helpers::test_account_state();
        let top = encode_chatroom_top_msg(&state, "123@chatroom", true, 999, 1, "Notice", "wxid_a", 1700000000, "999").unwrap();
        assert!(!top.is_empty());
        let admin = encode_chatroom_admin_op(&state, "123@chatroom", &["wxid_a".into()]).unwrap();
        assert!(!admin.is_empty());
        let owner = encode_transfer_owner(&state, "123@chatroom", "wxid_a").unwrap();
        assert!(!owner.is_empty());
        let verify = encode_mod_chatroom_access_verify("123@chatroom", true).unwrap();
        assert!(!verify.is_empty());
        assert_eq!(CHATROOM_TOP_MSG_CGI, 11965);

        let base_ok = p::message(&[p::int32(1, 0)]).unwrap();
        let item = p::message(&[
            p::uint(1, 7),
            p::bytes(2, b"wxid_op"),
            p::uint(3, 88888),
            p::uint(4, 1),
            p::bytes(5, b"Pinned Notice"),
            p::bytes(6, b"wxid_sender"),
        ])
        .unwrap();
        let top_info = p::message(&[p::bytes(1, &item)]).unwrap();
        let resp = p::message(&[p::bytes(1, &base_ok), p::bytes(2, &top_info)]).unwrap();
        let decoded = decode_chatroom_top_msg_detail(&resp).unwrap();
        assert_eq!(decoded.len(), 1);
        assert_eq!(decoded[0].top_id, 7);
        assert_eq!(decoded[0].new_msg_id, 88888);
        assert_eq!(decoded[0].summary, "Pinned Notice");
        assert_eq!(decoded[0].sender, "wxid_sender");

        let detail = p::message(&[p::bytes(1, &base_ok), p::bytes(14, &top_info)]).unwrap();
        let from_detail = decode_chatroom_info_detail_top_msgs(&detail).unwrap();
        assert_eq!(from_detail.len(), 1);
        assert_eq!(from_detail[0].top_id, 7);
        assert_eq!(from_detail[0].sender, "wxid_sender");
        assert_eq!(from_detail[0].op_user_name, "wxid_op");
    }
}
