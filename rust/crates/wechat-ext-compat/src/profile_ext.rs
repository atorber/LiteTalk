//! Personal QR code, own profile edits, pat suffix, HD avatar upload, and online device info.

use anyhow::{ensure, Result};
use base64::{engine::general_purpose::STANDARD, Engine};
use serde::{Deserialize, Serialize};
use std::borrow::Cow;
use wechat_ext_rpc::{ExtensionRpcSession, ExtensionService};
use wechat_protocol::{crypto, protobuf as p, AccountState, MAX_MESSAGE_BYTES};

use crate::pb_helpers::{
    base_req, base_req_for, build_oplog_request, call_cgi_with_ios_fallback, check_base_response,
    decode_oplog_response_checked, opt_i32, opt_str, opt_u32, opt_u64, repeated_bytes, sk_string,
};

pub const GET_QRCODE_CGI: u16 = 168;
pub const GET_QRCODE_PATH: &str = "/cgi-bin/micromsg-bin/getqrcode";
pub const GET_PROFILE_CGI: u16 = 302;
pub const GET_PROFILE_PATH: &str = "/cgi-bin/micromsg-bin/getprofile";
pub const GET_ONLINE_INFO_CGI: u16 = 526;
pub const GET_ONLINE_INFO_PATH: &str = "/cgi-bin/micromsg-bin/getonlineinfo";
pub const GET_EXT_DEVICE_INFO_CGI: u16 = 17692;
pub const GET_EXT_DEVICE_INFO_PATH: &str = "/cgi-bin/micromsg-bin/getextdeviceinfo";
pub const LOGOUT_WEB_WX_CGI: u16 = 281;
pub const LOGOUT_WEB_WX_PATH: &str = "/cgi-bin/micromsg-bin/logoutwebwx";
pub const EXT_DEVICE_CONTROL_CGI: u16 = 792;
pub const EXT_DEVICE_CONTROL_PATH: &str = "/cgi-bin/micromsg-bin/extdevicecontrol";
pub const EXT_DEVICE_OPLOG_CGI: u16 = 4048;
pub const EXT_DEVICE_OPLOG_PATH: &str = "/cgi-bin/micromsg-bin/extdeviceoplog";
pub const EXT_DEVICE_LOGIN_CONFIRM_GET_CGI: u16 = 971;
pub const EXT_DEVICE_LOGIN_CONFIRM_GET_PATH: &str = "/cgi-bin/micromsg-bin/extdeviceloginconfirmget";
pub const EXT_DEVICE_LOGIN_CONFIRM_OK_CGI: u16 = 972;
pub const EXT_DEVICE_LOGIN_CONFIRM_OK_PATH: &str = "/cgi-bin/micromsg-bin/extdeviceloginconfirmok";
pub const EXT_DEVICE_LOGIN_CONFIRM_CANCEL_CGI: u16 = 973;
pub const EXT_DEVICE_LOGIN_CONFIRM_CANCEL_PATH: &str = "/cgi-bin/micromsg-bin/extdeviceloginconfirmcancel";
pub const UPLOAD_HD_HEAD_IMG_CGI: u16 = 157;
pub const UPLOAD_HD_HEAD_IMG_PATH: &str = "/cgi-bin/micromsg-bin/uploadhdheadimg";
pub const OPLOG_CGI: u16 = 681;
pub const OPLOG_PATH: &str = "/cgi-bin/micromsg-bin/oplog";

pub const MOD_USER_INFO_CMD_ID: u32 = 1;
pub const MOD_FUNCTION_SWITCH_CMD_ID: u32 = 23;
pub const MOD_PAT_SUFFIX_CMD_ID: u32 = 222;

const AVATAR_CHUNK_BYTES: usize = 32 * 1024;
const MAX_AVATAR_BYTES: usize = 2 * 1024 * 1024;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct PersonalQrCode {
    pub image_bytes: Vec<u8>,
    pub style: u32,
    pub footer_wording: Option<String>,
    pub qrcode_url: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct OwnProfileInfo {
    pub username: String,
    pub alias: String,
    pub nickname: String,
    pub sex: i32,
    pub country: String,
    pub province: String,
    pub city: String,
    pub signature: String,
    pub bind_mobile: String,
    pub big_head_img_url: Option<String>,
    pub small_head_img_url: Option<String>,
    pub pat_suffix: String,
    pub text_status_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub text_status: Option<crate::ecosystem_ext::DecodedTextStatus>,
    #[serde(default)]
    pub bind_uin: u64,
    #[serde(default)]
    pub status: u64,
    #[serde(default)]
    pub plugin_flag: u64,
    #[serde(default)]
    pub plugin_switch: u64,
    #[serde(default)]
    pub ext_status: u64,
    #[serde(default)]
    pub ext_status2: u64,
    #[serde(default)]
    pub discovery_page_ctrl_flag: u64,
    #[serde(default)]
    pub sns_flag: u32,
    #[serde(default)]
    pub sns_bgimg_id: String,
    #[serde(default)]
    pub sns_bgobject_id: u64,
    #[serde(default)]
    pub sns_flag_ex: u32,
    #[serde(default)]
    pub sns_privacy_recent: u32,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct OnlineDeviceEntry {
    pub device_type: u32,
    pub online_status: u32,
    pub client_version: u32,
    pub icon_type: u32,
    pub device_name: String,
    pub wording: String,
    pub uuid: Option<String>,
    pub device_host_name: Option<String>,
    pub device_id_base64: Option<String>,
    pub flag: u32,
    pub stype: u32,
    pub is_locked: bool,
    pub show_auto_login: bool,
    pub auto_login_enabled: bool,
    pub banner_title: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct OnlineDevicesReply {
    pub online_count: u32,
    pub devices: Vec<OnlineDeviceEntry>,
    pub summary_xml: Option<String>,
    pub flag: u32,
    pub summary_text: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct ExtDeviceDetailInfo {
    pub ext_device_name: String,
    pub ext_device_type: String,
    pub ext_device_online: bool,
    pub enable_ext_device_auto_login: bool,
    pub ext_device_last_login_time: u64,
    pub ext_device_client_version: u32,
    pub support_ext_device_auto_login: bool,
    pub ext_device_uuid: String,
    pub wording: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct OwnProfileUpdate {
    pub nickname: Option<String>,
    pub signature: Option<String>,
    pub sex: Option<i32>,
    pub country: Option<String>,
    pub province: Option<String>,
    pub city: Option<String>,
}

pub fn encode_personal_qrcode_req_with_base(
    state: &AccountState,
    style: u32,
    op_code: u32,
    ios: bool,
) -> Result<Vec<u8>> {
    let effective_style = if !ios && style == 0 { 994 } else { style };
    p::message(&[
        p::bytes(1, &base_req_for(state, ios)?),
        p::bytes(2, &sk_string(&state.own_username)?),
        p::uint(3, u64::from(effective_style)),
        p::uint(4, u64::from(op_code)),
    ])
}

pub fn encode_personal_qrcode_req(state: &AccountState, style: u32, op_code: u32) -> Result<Vec<u8>> {
    encode_personal_qrcode_req_with_base(state, style, op_code, false)
}

pub fn decode_personal_qrcode_resp(raw: &[u8]) -> Result<PersonalQrCode> {
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "personal_qr_too_large");
    let f = p::decode(raw)?;
    check_base_response(ExtensionService::Profile, &f)?;
    let image_bytes = match p::optional_data(&f, 2)? {
        Some(qr_buf) => p::unbuffer(qr_buf)?,
        None => Vec::new(),
    };
    ensure!(image_bytes.len() <= 2 * 1024 * 1024, "invalid_qr_image");
    let qrcode_url = opt_str(&f, 9)?;
    ensure!(
        !image_bytes.is_empty() || qrcode_url.is_some(),
        "invalid_qr_image"
    );
    Ok(PersonalQrCode {
        image_bytes,
        style: opt_u32(&f, 5)?.unwrap_or(0),
        footer_wording: opt_str(&f, 6)?,
        qrcode_url,
    })
}

pub async fn fetch_personal_qrcode_guarded<F: Fn() -> Result<()>>(
    rpc: &ExtensionRpcSession,
    style: u32,
    before_submit: F,
) -> Result<PersonalQrCode> {
    call_cgi_with_ios_fallback(
        rpc,
        |state, ios| {
            Ok((
                GET_QRCODE_CGI,
                Cow::Borrowed(GET_QRCODE_PATH),
                encode_personal_qrcode_req_with_base(state, style, 0, ios)?,
            ))
        },
        |_, raw| decode_personal_qrcode_resp(raw),
        before_submit,
    )
    .await
}

pub fn encode_mod_user_info_oplog(state: &AccountState, update: &OwnProfileUpdate) -> Result<Vec<u8>> {
    let mut bit_flag: u32 = 0;
    let mut fields = Vec::new();
    let nick_str = if let Some(nick) = update.nickname.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        ensure!(nick.chars().count() <= 32, "nickname_too_long");
        bit_flag |= 0x2;
        nick
    } else {
        ""
    };
    if let Some(sex) = update.sex.filter(|s| (0..=2).contains(s)) {
        bit_flag |= 0x10;
        fields.push(p::int32(10, sex));
    }
    if let Some(prov) = update.province.as_deref().map(str::trim) {
        if !prov.is_empty() {
            bit_flag |= 0x20;
            fields.push(p::bytes(11, prov.as_bytes()));
        }
    }
    if let Some(city) = update.city.as_deref().map(str::trim) {
        if !city.is_empty() {
            bit_flag |= 0x40;
            fields.push(p::bytes(12, city.as_bytes()));
        }
    }
    if let Some(sig) = update.signature.as_deref().map(str::trim) {
        ensure!(sig.chars().count() <= 60, "signature_too_long");
        bit_flag |= 0x80;
        fields.push(p::bytes(13, sig.as_bytes()));
    }
    if let Some(country) = update.country.as_deref().map(str::trim) {
        if !country.is_empty() {
            bit_flag |= 0x200;
            fields.push(p::bytes(38, country.as_bytes()));
        }
    }
    ensure!(bit_flag != 0, "empty_profile_update");
    // Required ModUserInfo fields 1..8
    let mut all = vec![
        p::uint(1, u64::from(bit_flag)),
        p::bytes(2, &sk_string(&state.own_username)?),
        p::bytes(3, &sk_string(nick_str)?),
        p::uint(4, 0),
        p::bytes(5, &sk_string("")?),
        p::bytes(6, &sk_string("")?),
        p::uint(7, 0),
        p::uint(8, 0),
    ];
    all.extend(fields);
    let mod_buf = p::message(&all)?;
    build_oplog_request(MOD_USER_INFO_CMD_ID, &mod_buf)
}

pub fn encode_mod_pat_suffix_oplog(suffix: &str) -> Result<Vec<u8>> {
    let trimmed = suffix.trim();
    ensure!(trimmed.chars().count() <= 20 && !trimmed.chars().any(char::is_control), "invalid_pat_suffix");
    let buf = p::message(&[p::bytes(1, trimmed.as_bytes())])?;
    build_oplog_request(MOD_PAT_SUFFIX_CMD_ID, &buf)
}

pub async fn update_own_profile_guarded<F: FnOnce() -> Result<()>>(
    rpc: &ExtensionRpcSession,
    update: OwnProfileUpdate,
    before_submit: F,
) -> Result<()> {
    rpc.call_cgi_guarded(
        |state| {
            Ok((
                OPLOG_CGI,
                Cow::Borrowed(OPLOG_PATH),
                encode_mod_user_info_oplog(state, &update)?,
            ))
        },
        |_, raw| decode_oplog_response_checked(ExtensionService::Profile, raw),
        before_submit,
    )
    .await
}

pub async fn update_pat_suffix_guarded<F: FnOnce() -> Result<()>>(
    rpc: &ExtensionRpcSession,
    suffix: &str,
    before_submit: F,
) -> Result<()> {
    let body = encode_mod_pat_suffix_oplog(suffix)?;
    rpc.call_cgi_guarded(
        |_| Ok((OPLOG_CGI, Cow::Borrowed(OPLOG_PATH), body)),
        |_, raw| decode_oplog_response_checked(ExtensionService::Profile, raw),
        before_submit,
    )
    .await
}

pub async fn upload_hd_head_img_guarded<F: Fn() -> Result<()>>(
    rpc: &ExtensionRpcSession,
    jpeg_bytes: &[u8],
    before_submit: F,
) -> Result<(Option<String>, Option<String>)> {
    ensure!(!jpeg_bytes.is_empty() && jpeg_bytes.len() <= MAX_AVATAR_BYTES, "invalid_avatar_size");
    let total = jpeg_bytes.len() as u32;
    let md5_hex = hex::encode(crypto::md5(jpeg_bytes));
    let mut big_url = None;
    let mut small_url = None;
    let mut pos = 0usize;
    while pos < jpeg_bytes.len() {
        let end = (pos + AVATAR_CHUNK_BYTES).min(jpeg_bytes.len());
        let chunk = &jpeg_bytes[pos..end];
        let start_pos = pos as u32;
        let md5_copy = md5_hex.clone();
        let (b, s) = rpc
            .call_cgi_guarded(
                |state| {
                    let req = p::message(&[
                        p::bytes(1, &base_req(state)?),
                        p::uint(2, u64::from(total)),
                        p::uint(3, u64::from(start_pos)),
                        p::uint(4, 1),
                        p::bytes(5, &p::buffer(chunk)),
                        p::bytes(6, md5_copy.as_bytes()),
                        p::bytes(7, state.own_username.as_bytes()),
                        p::bytes(10, md5_copy.as_bytes()),
                        p::uint(11, 1),
                    ])?;
                    Ok((UPLOAD_HD_HEAD_IMG_CGI, Cow::Borrowed(UPLOAD_HD_HEAD_IMG_PATH), req))
                },
                |_, raw| {
                    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "avatar_upload_too_large");
                    let f = p::decode(raw)?;
                    check_base_response(ExtensionService::Profile, &f)?;
                    Ok((opt_str(&f, 5)?, opt_str(&f, 6)?))
                },
                &before_submit,
            )
            .await?;
        if b.is_some() {
            big_url = b;
        }
        if s.is_some() {
            small_url = s;
        }
        pos = end;
    }
    Ok((big_url, small_url))
}

fn decode_sk_string(fields: &[p::Field], tag: u32) -> Result<Option<String>> {
    match p::optional_data(fields, tag)? {
        Some(bytes) => {
            if let Ok(sf) = p::decode(bytes) {
                if let Some(s) = opt_str(&sf, 1)? {
                    return Ok(Some(s));
                }
            }
            Ok(std::str::from_utf8(bytes)
                .ok()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned))
        }
        None => Ok(None),
    }
}

pub fn encode_get_profile_req_with_base(state: &AccountState, ios: bool) -> Result<Vec<u8>> {
    p::message(&[
        p::bytes(1, &base_req_for(state, ios)?),
        p::bytes(2, state.own_username.as_bytes()),
    ])
}

pub fn decode_get_profile_resp(raw: &[u8]) -> Result<OwnProfileInfo> {
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "get_profile_too_large");
    let f = p::decode(raw)?;
    check_base_response(ExtensionService::Profile, &f)?;

    let (mut bind_uin, mut status, mut plugin_flag, mut plugin_switch) = (0u64, 0u64, 0u64, 0u64);
    let (mut username, mut alias, mut nickname, mut sex, mut country, mut province, mut city, mut signature, mut bind_mobile) =
        (String::new(), String::new(), String::new(), 0, String::new(), String::new(), String::new(), String::new(), String::new());
    if let Some(ui_bytes) = p::optional_data(&f, 2)? {
        let uf = p::decode(ui_bytes)?;
        username = decode_sk_string(&uf, 2)?.unwrap_or_default();
        nickname = decode_sk_string(&uf, 3)?.unwrap_or_default();
        bind_uin = opt_u64(&uf, 4).ok().flatten().unwrap_or(0);
        bind_mobile = decode_sk_string(&uf, 6)?.unwrap_or_default();
        status = opt_u64(&uf, 7).ok().flatten().unwrap_or(0);
        sex = opt_i32(&uf, 10)?.unwrap_or(0);
        province = opt_str(&uf, 11)?.unwrap_or_default();
        city = opt_str(&uf, 12)?.unwrap_or_default();
        signature = opt_str(&uf, 13)?.unwrap_or_default();
        plugin_flag = opt_u64(&uf, 16).ok().flatten().unwrap_or(0);
        plugin_switch = opt_u64(&uf, 25).ok().flatten().unwrap_or(0);
        alias = opt_str(&uf, 27)?.unwrap_or_default();
        country = opt_str(&uf, 38)?.unwrap_or_default();
    }

    let (mut big_head_img_url, mut small_head_img_url, mut pat_suffix, mut text_status_id) =
        (None, None, String::new(), None);
    let (mut ext_status, mut ext_status2, mut discovery_page_ctrl_flag) = (0u64, 0u64, 0u64);
    let (mut sns_flag, mut sns_bgimg_id, mut sns_bgobject_id, mut sns_flag_ex, mut sns_privacy_recent) =
        (0u32, String::new(), 0u64, 0u32, 0u32);
    let mut text_status: Option<crate::ecosystem_ext::DecodedTextStatus> = None;
    if let Some(ext_bytes) = p::optional_data(&f, 3)? {
        let ef = p::decode(ext_bytes)?;
        if let Some(sns_bytes) = p::optional_data(&ef, 1)? {
            let sf = p::decode(sns_bytes)?;
            sns_flag = opt_u32(&sf, 1)?.unwrap_or(0);
            sns_bgimg_id = opt_str(&sf, 2)?.unwrap_or_default();
            sns_bgobject_id = opt_u64(&sf, 3)?.unwrap_or(0);
            sns_flag_ex = opt_u32(&sf, 4)?.unwrap_or(0);
            sns_privacy_recent = opt_u32(&sf, 5)?.unwrap_or(0);
        }
        if bind_mobile.is_empty() {
            bind_mobile = opt_str(&ef, 8)?.unwrap_or_default();
        }
        big_head_img_url = opt_str(&ef, 9)?;
        small_head_img_url = opt_str(&ef, 10)?;
        pat_suffix = opt_str(&ef, 38)?.unwrap_or_default();
        text_status_id = opt_str(&ef, 49)?;
        text_status = crate::ecosystem_ext::decode_status_ext_info_full(
            text_status_id.as_deref(),
            opt_str(&ef, 36)?.as_deref(),
            opt_str(&ef, 51)?.as_deref(),
        );
        ext_status = opt_u64(&ef, 30).ok().flatten().unwrap_or(0);
        discovery_page_ctrl_flag = opt_u64(&ef, 59).ok().flatten().unwrap_or(0);
        ext_status2 = opt_u64(&ef, 60).ok().flatten().unwrap_or(0);
    }

    Ok(OwnProfileInfo {
        username,
        alias,
        nickname,
        sex,
        country,
        province,
        city,
        signature,
        bind_mobile,
        big_head_img_url,
        small_head_img_url,
        pat_suffix,
        text_status_id,
        text_status,
        bind_uin,
        status,
        plugin_flag,
        plugin_switch,
        ext_status,
        ext_status2,
        discovery_page_ctrl_flag,
        sns_flag,
        sns_bgimg_id,
        sns_bgobject_id,
        sns_flag_ex,
        sns_privacy_recent,
    })
}

pub async fn fetch_own_profile_guarded<F: Fn() -> Result<()>>(
    rpc: &ExtensionRpcSession,
    before_submit: F,
) -> Result<OwnProfileInfo> {
    call_cgi_with_ios_fallback(
        rpc,
        |state, ios| {
            Ok((
                GET_PROFILE_CGI,
                Cow::Borrowed(GET_PROFILE_PATH),
                encode_get_profile_req_with_base(state, ios)?,
            ))
        },
        |_, raw| decode_get_profile_resp(raw),
        before_submit,
    )
    .await
}

fn device_type_label(device_type: u32, icon_type: u32, client_version: u32) -> &'static str {
    let ver_hi = client_version >> 24;
    if ver_hi == 0xF2 || matches!(device_type, 14 | 15 | 20) {
        return "Linux 电脑";
    }
    match (device_type, icon_type) {
        (1, _) | (_, 1) => "Windows 电脑",
        (2, _) | (_, 2) => "Mac 电脑",
        (3, _) | (_, 3) => "iPad",
        (4, _) | (_, 4) => "网页版微信",
        (5, _) | (_, 5) => "Apple Watch",
        (6, _) | (7, _) => "桌面端",
        _ => "电脑",
    }
}

fn extract_xml_tag(xml: &str, tag_name: &str) -> Option<String> {
    if !xml.contains('<') {
        return None;
    }
    roxmltree::Document::parse(xml)
        .ok()
        .and_then(|doc| {
            doc.descendants()
                .find(|n| n.tag_name().name() == tag_name)
                .and_then(|n| n.text())
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned)
        })
}

pub fn decode_get_online_info(raw: &[u8]) -> Result<OnlineDevicesReply> {
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "online_info_too_large");
    let f = p::decode(raw)?;
    check_base_response(ExtensionService::Profile, &f)?;
    let online_count = opt_u32(&f, 2)?.unwrap_or(0);
    let summary_xml = opt_str(&f, 4)?;
    let reply_flag = opt_u32(&f, 5)?.unwrap_or(0);
    let summary_text = summary_xml
        .as_deref()
        .and_then(|xml| extract_xml_tag(xml, "summary").or_else(|| (!xml.contains('<')).then(|| xml.to_owned())));
    let mut devices = Vec::new();
    for entry in repeated_bytes(&f, 3) {
        let df = p::decode(entry)?;
        let device_type = opt_u32(&df, 1)?.unwrap_or(0);
        let device_id_base64 = p::optional_data(&df, 2)?
            .filter(|b| !b.is_empty())
            .map(|b| STANDARD.encode(b));
        let wording_xml = opt_str(&df, 3)?.unwrap_or_default();
        let online_status = opt_u32(&df, 5)?.unwrap_or(0);
        let client_version = opt_u32(&df, 7)?.unwrap_or(0);
        let icon_type = opt_u32(&df, 8)?.unwrap_or(0);
        let flag = opt_u32(&df, 9)?.unwrap_or(reply_flag);
        let uuid = opt_str(&df, 10)?;
        let stype = opt_u32(&df, 11)?.unwrap_or(0);

        let xml_title = extract_xml_tag(&wording_xml, "title");
        let xml_host = extract_xml_tag(&wording_xml, "device_name");
        let xml_summary = extract_xml_tag(&wording_xml, "summary");

        let fallback_label = device_type_label(device_type, icon_type, client_version).to_owned();
        let device_name = xml_title.unwrap_or_else(|| fallback_label.clone());
        let wording = xml_summary
            .clone()
            .or_else(|| xml_host.clone())
            .or_else(|| (!wording_xml.is_empty() && !wording_xml.contains('<')).then(|| wording_xml.clone()))
            .unwrap_or_else(|| device_name.clone());

        let is_locked = ((online_status >> 2) & 1) != 0;
        let show_auto_login = ((flag >> 11) & 1) != 0;
        let auto_login_enabled = show_auto_login && (((flag >> 12) & 1) != 0);
        let banner_title = summary_text
            .clone()
            .or(xml_summary)
            .unwrap_or_else(|| format!("已登录 {device_name}"));

        devices.push(OnlineDeviceEntry {
            device_type,
            online_status,
            client_version,
            icon_type,
            device_name,
            wording,
            uuid,
            device_host_name: xml_host,
            device_id_base64,
            flag,
            stype,
            is_locked,
            show_auto_login,
            auto_login_enabled,
            banner_title,
        });
    }
    Ok(OnlineDevicesReply {
        online_count,
        devices,
        summary_xml,
        flag: reply_flag,
        summary_text,
    })
}

pub async fn fetch_ext_device_info_guarded<F: Fn() -> Result<()>>(
    rpc: &ExtensionRpcSession,
    uuid: &str,
    before_submit: F,
) -> Result<ExtDeviceDetailInfo> {
    let uuid_s = uuid.trim().to_owned();
    ensure!(!uuid_s.is_empty(), "missing_device_uuid");
    call_cgi_with_ios_fallback(
        rpc,
        |state, ios| {
            let req = p::message(&[
                p::bytes(1, &base_req_for(state, ios)?),
                p::bytes(2, uuid_s.as_bytes()),
            ])?;
            Ok((GET_EXT_DEVICE_INFO_CGI, Cow::Borrowed(GET_EXT_DEVICE_INFO_PATH), req))
        },
        |_, raw| {
            ensure!(raw.len() <= MAX_MESSAGE_BYTES, "ext_device_info_too_large");
            let f = p::decode(raw)?;
            check_base_response(ExtensionService::Profile, &f)?;
            Ok(ExtDeviceDetailInfo {
                ext_device_name: opt_str(&f, 2)?.unwrap_or_default(),
                ext_device_type: opt_str(&f, 3)?.unwrap_or_default(),
                ext_device_online: opt_u32(&f, 4)?.unwrap_or(0) != 0,
                enable_ext_device_auto_login: opt_u32(&f, 5)?.unwrap_or(0) != 0,
                ext_device_last_login_time: opt_u64(&f, 6)?.unwrap_or(0),
                ext_device_client_version: opt_u32(&f, 7)?.unwrap_or(0),
                support_ext_device_auto_login: opt_u32(&f, 8)?.unwrap_or(0) != 0,
                ext_device_uuid: opt_str(&f, 9)?.unwrap_or_default(),
                wording: opt_str(&f, 10)?.unwrap_or_default(),
            })
        },
        before_submit,
    )
    .await
}

pub async fn logout_ext_device_guarded<F: Fn() -> Result<()>>(
    rpc: &ExtensionRpcSession,
    device_type: u32,
    client_version: u32,
    uuid: Option<&str>,
    before_submit: F,
) -> Result<()> {
    let uuid_s = uuid.unwrap_or("").trim().to_owned();
    call_cgi_with_ios_fallback(
        rpc,
        |state, ios| {
            let mut fields = vec![
                p::bytes(1, &base_req_for(state, ios)?),
                p::uint(2, 1),
                p::uint(3, u64::from(device_type)),
                p::uint(4, u64::from(client_version)),
            ];
            if !uuid_s.is_empty() {
                fields.push(p::bytes(5, uuid_s.as_bytes()));
            }
            Ok((LOGOUT_WEB_WX_CGI, Cow::Borrowed(LOGOUT_WEB_WX_PATH), p::message(&fields)?))
        },
        |_, raw| {
            let f = p::decode(raw)?;
            check_base_response(ExtensionService::Profile, &f)
        },
        before_submit,
    )
    .await
}

pub async fn control_ext_device_lock_guarded<F: Fn() -> Result<()>>(
    rpc: &ExtensionRpcSession,
    lock: bool,
    device_type: u32,
    uuid: Option<&str>,
    before_submit: F,
) -> Result<()> {
    let uuid_s = uuid.unwrap_or("").trim().to_owned();
    // ExtDeviceControlRequest has NO BaseRequest: 1=opType(1=lock, 2=unlock), 2=lockDevice, 3=uuid, 4=scene(1)
    let mut fields = vec![
        p::uint(1, if lock { 1 } else { 2 }),
        p::uint(2, u64::from(device_type)),
    ];
    if !uuid_s.is_empty() {
        fields.push(p::bytes(3, uuid_s.as_bytes()));
    }
    fields.push(p::uint(4, 1));
    let body = p::message(&fields)?;
    rpc.call_cgi_guarded(
        |_| Ok((EXT_DEVICE_CONTROL_CGI, Cow::Borrowed(EXT_DEVICE_CONTROL_PATH), body.clone())),
        |_, raw| {
            let f = p::decode(raw)?;
            check_base_response(ExtensionService::Profile, &f)
        },
        before_submit,
    )
    .await
}

pub async fn oplog_ext_device_auto_login_guarded<F: Fn() -> Result<()>>(
    rpc: &ExtensionRpcSession,
    device_id: Option<&[u8]>,
    client_version: u32,
    uuid: Option<&str>,
    enabled: bool,
    before_submit: F,
) -> Result<()> {
    let dev_id = device_id.map(|b| b.to_vec());
    let uuid_s = uuid.unwrap_or("").trim().to_owned();
    call_cgi_with_ios_fallback(
        rpc,
        |state, ios| {
            let mut fields = vec![p::bytes(1, &base_req_for(state, ios)?)];
            if let Some(ref b) = dev_id {
                fields.push(p::bytes(2, b));
            }
            fields.push(p::uint(3, u64::from(client_version)));
            fields.push(p::uint(4, 1));
            fields.push(p::uint(5, if enabled { 1 } else { 0 }));
            if !uuid_s.is_empty() {
                fields.push(p::bytes(6, uuid_s.as_bytes()));
            }
            Ok((EXT_DEVICE_OPLOG_CGI, Cow::Borrowed(EXT_DEVICE_OPLOG_PATH), p::message(&fields)?))
        },
        |_, raw| {
            let f = p::decode(raw)?;
            check_base_response(ExtensionService::Profile, &f)
        },
        before_submit,
    )
    .await
}

pub async fn set_online_push_mute_guarded<F: FnOnce() -> Result<()>>(
    rpc: &ExtensionRpcSession,
    muted: bool,
    before_submit: F,
) -> Result<()> {
    // FunctionSwitch: 1=functionId(18), 2=switchValue(2=mute/close, 1=open)
    let buf = p::message(&[p::uint(1, 18), p::uint(2, if muted { 2 } else { 1 })])?;
    let body = build_oplog_request(MOD_FUNCTION_SWITCH_CMD_ID, &buf)?;
    rpc.call_cgi_guarded(
        |_| Ok((OPLOG_CGI, Cow::Borrowed(OPLOG_PATH), body)),
        |_, raw| decode_oplog_response_checked(ExtensionService::Profile, raw),
        before_submit,
    )
    .await
}

pub async fn fetch_online_info_guarded<F: Fn() -> Result<()>>(
    rpc: &ExtensionRpcSession,
    language: &str,
    before_submit: F,
) -> Result<OnlineDevicesReply> {
    let lang = if language.trim().is_empty() { "zh_CN" } else { language.trim() }.to_owned();
    call_cgi_with_ios_fallback(
        rpc,
        |state, ios| {
            let req = p::message(&[
                p::bytes(1, &base_req_for(state, ios)?),
                p::bytes(2, lang.as_bytes()),
                p::uint(3, 0),
            ])?;
            Ok((GET_ONLINE_INFO_CGI, Cow::Borrowed(GET_ONLINE_INFO_PATH), req))
        },
        |_, raw| decode_get_online_info(raw),
        before_submit,
    )
    .await
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct ExtDeviceLoginConfirmReply {
    pub op: String,
    pub ok: bool,
    pub device_name: String,
    pub title: String,
    pub content: String,
    pub warning: String,
    pub button_ok: String,
    pub button_cancel: String,
    pub auto_login_tip: String,
    pub need_show_sync_msg_button: bool,
    pub login_client_version: u32,
    pub icon_type: u32,
    pub expired: bool,
    pub error_message: Option<String>,
    pub spam_verify_url: Option<String>,
}

pub fn decode_ext_device_login_confirm_get_resp(raw: &[u8]) -> Result<ExtDeviceLoginConfirmReply> {
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "ext_device_login_confirm_too_large");
    let f = p::decode(raw)?;
    check_base_response(ExtensionService::Profile, &f)?;

    let device_name = opt_str(&f, 5)?.unwrap_or_default();
    let login_client_version = opt_u32(&f, 6)?.unwrap_or(0);
    let auto_login_tip = opt_str(&f, 8)?.unwrap_or_default();
    let need_show_sync_msg_button = opt_u32(&f, 9)?.unwrap_or(0) != 0;

    if let Some(ok_bytes) = p::optional_data(&f, 2)? {
        let okf = p::decode(ok_bytes)?;
        let icon_type = opt_u32(&okf, 1)?.unwrap_or(0);
        let content = opt_str(&okf, 2)?.unwrap_or_default();
        let button_ok = opt_str(&okf, 3)?.unwrap_or_else(|| "登录".to_owned());
        let button_cancel = opt_str(&okf, 4)?.unwrap_or_else(|| "取消登录".to_owned());
        let title = opt_str(&okf, 8)?.unwrap_or_else(|| {
            if device_name.is_empty() {
                "确认登录".to_owned()
            } else {
                format!("{device_name} 登录确认")
            }
        });
        let warning = opt_str(&okf, 9)?.unwrap_or_default();
        let spam_verify_url = opt_str(&okf, 11)?;
        return Ok(ExtDeviceLoginConfirmReply {
            op: "get".to_owned(),
            ok: true,
            device_name,
            title,
            content,
            warning,
            button_ok,
            button_cancel,
            auto_login_tip,
            need_show_sync_msg_button,
            login_client_version,
            icon_type,
            expired: false,
            error_message: None,
            spam_verify_url,
        });
    }

    if let Some(err_bytes) = p::optional_data(&f, 3)? {
        let ef = p::decode(err_bytes)?;
        let content = opt_str(&ef, 2)?.unwrap_or_default();
        let title = opt_str(&ef, 3)?.unwrap_or_else(|| "无法确认登录".to_owned());
        return Ok(ExtDeviceLoginConfirmReply {
            op: "get".to_owned(),
            ok: false,
            device_name,
            title: title.clone(),
            content: content.clone(),
            warning: String::new(),
            button_ok: opt_str(&ef, 4)?.unwrap_or_default(),
            button_cancel: String::new(),
            auto_login_tip,
            need_show_sync_msg_button: false,
            login_client_version,
            icon_type: opt_u32(&ef, 1)?.unwrap_or(0),
            expired: false,
            error_message: Some(if content.is_empty() { title.clone() } else { content }),
            spam_verify_url: None,
        });
    }

    let expired = p::optional_data(&f, 4)?.is_some();
    Ok(ExtDeviceLoginConfirmReply {
        op: "get".to_owned(),
        ok: !expired,
        device_name,
        title: if expired { "二维码已过期".to_owned() } else { "登录确认".to_owned() },
        content: if expired { "桌面端登录二维码已过期，请刷新后重试。".to_owned() } else { String::new() },
        warning: String::new(),
        button_ok: "登录".to_owned(),
        button_cancel: "取消".to_owned(),
        auto_login_tip,
        need_show_sync_msg_button,
        login_client_version,
        icon_type: 0,
        expired,
        error_message: if expired { Some("二维码已过期".to_owned()) } else { None },
        spam_verify_url: None,
    })
}

pub async fn ext_device_login_confirm_guarded<F: Fn() -> Result<()>>(
    rpc: &ExtensionRpcSession,
    op: &str,
    login_url: &str,
    sync_msg: bool,
    enable_auto_login: bool,
    before_submit: F,
) -> Result<ExtDeviceLoginConfirmReply> {
    let url = login_url.trim().to_owned();
    ensure!(!url.is_empty() && url.len() <= 2048, "invalid_login_url");
    let op_s = op.trim().to_owned();
    match op_s.as_str() {
        "get" => {
            crate::pb_helpers::call_cgi_ios_first(
                rpc,
                move |_, _| {
                    let req = p::message(&[
                        p::bytes(1, url.as_bytes()),
                        p::bytes(2, b"iPhone"),
                    ])?;
                    Ok((
                        EXT_DEVICE_LOGIN_CONFIRM_GET_CGI,
                        Cow::Borrowed(EXT_DEVICE_LOGIN_CONFIRM_GET_PATH),
                        req,
                    ))
                },
                |_, raw| decode_ext_device_login_confirm_get_resp(raw),
                before_submit,
            )
            .await
        }
        "ok" => {
            rpc.call_cgi_guarded_with_client_version(
                Some(crate::pb_helpers::IOS_CLIENT_VERSION),
                move |_| {
                    let req = p::message(&[
                        p::bytes(1, url.as_bytes()),
                        crate::pb_helpers::boolean(4, sync_msg),
                        p::uint(5, 0),
                        crate::pb_helpers::boolean(7, enable_auto_login),
                        crate::pb_helpers::boolean(8, sync_msg),
                    ])?;
                    Ok((
                        EXT_DEVICE_LOGIN_CONFIRM_OK_CGI,
                        Cow::Borrowed(EXT_DEVICE_LOGIN_CONFIRM_OK_PATH),
                        req,
                    ))
                },
                |_, raw| {
                    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "ext_device_login_ok_too_large");
                    let f = p::decode(raw)?;
                    check_base_response(ExtensionService::Profile, &f)?;
                    Ok(ExtDeviceLoginConfirmReply {
                        op: "ok".to_owned(),
                        ok: true,
                        device_name: String::new(),
                        title: "已确认登录".to_owned(),
                        content: String::new(),
                        warning: String::new(),
                        button_ok: String::new(),
                        button_cancel: String::new(),
                        auto_login_tip: String::new(),
                        need_show_sync_msg_button: false,
                        login_client_version: 0,
                        icon_type: 0,
                        expired: false,
                        error_message: None,
                        spam_verify_url: None,
                    })
                },
                before_submit,
            )
            .await
        }
        "cancel" => {
            rpc.call_cgi_guarded_with_client_version(
                Some(crate::pb_helpers::IOS_CLIENT_VERSION),
                move |_| {
                    let req = p::message(&[p::bytes(1, url.as_bytes())])?;
                    Ok((
                        EXT_DEVICE_LOGIN_CONFIRM_CANCEL_CGI,
                        Cow::Borrowed(EXT_DEVICE_LOGIN_CONFIRM_CANCEL_PATH),
                        req,
                    ))
                },
                |_, raw| {
                    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "ext_device_login_cancel_too_large");
                    let f = p::decode(raw)?;
                    check_base_response(ExtensionService::Profile, &f)?;
                    Ok(ExtDeviceLoginConfirmReply {
                        op: "cancel".to_owned(),
                        ok: true,
                        device_name: String::new(),
                        title: "已取消登录".to_owned(),
                        content: String::new(),
                        warning: String::new(),
                        button_ok: String::new(),
                        button_cancel: String::new(),
                        auto_login_tip: String::new(),
                        need_show_sync_msg_button: false,
                        login_client_version: 0,
                        icon_type: 0,
                        expired: false,
                        error_message: None,
                        spam_verify_url: None,
                    })
                },
                before_submit,
            )
            .await
        }
        _ => anyhow::bail!("unsupported_ext_device_login_op"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn encodes_profile_and_decodes_online_devices() {
        let state = crate::pb_helpers::test_account_state();
        let qr_req = encode_personal_qrcode_req(&state, 0, 0).unwrap();
        assert!(!qr_req.is_empty());
        assert_eq!(opt_u32(&p::decode(&qr_req).unwrap(), 3).unwrap(), Some(994));
        assert!(!encode_mod_pat_suffix_oplog("的头").unwrap().is_empty());
        assert!(encode_mod_pat_suffix_oplog(&"a".repeat(25)).is_err());

        // Verify ModUserInfo encodes required fields 1..8
        let oplog = encode_mod_user_info_oplog(
            &state,
            &OwnProfileUpdate {
                nickname: None,
                signature: Some("Hello".into()),
                sex: None,
                country: None,
                province: None,
                city: None,
            },
        )
        .unwrap();
        let top = p::decode(&oplog).unwrap();
        let cmd_list = p::decode(p::data(&top, 1).unwrap()).unwrap();
        let cmd_item = p::decode(p::data(&cmd_list, 2).unwrap()).unwrap();
        let mod_buf = p::unbuffer(p::data(&cmd_item, 2).unwrap()).unwrap();
        let mf = p::decode(&mod_buf).unwrap();
        for req_tag in 1..=8 {
            assert!(p::optional(&mf, req_tag).unwrap().is_some(), "missing ModUserInfo tag {req_tag}");
        }

        // Verify GetQRCodeResponse non-sequential tags 5/6/9 and URL-only response
        let base_ok = p::message(&[p::int32(1, 0)]).unwrap();
        let qr_url_resp = p::message(&[
            p::bytes(1, &base_ok),
            p::uint(5, 994),
            p::bytes(6, b"Scan to add"),
            p::bytes(9, b"https://u.wechat.com/test123"),
        ])
        .unwrap();
        let qr_dec = decode_personal_qrcode_resp(&qr_url_resp).unwrap();
        assert!(qr_dec.image_bytes.is_empty());
        assert_eq!(qr_dec.style, 994);
        assert_eq!(qr_dec.footer_wording.as_deref(), Some("Scan to add"));
        assert_eq!(qr_dec.qrcode_url.as_deref(), Some("https://u.wechat.com/test123"));

        let dev = p::message(&[
            p::uint(1, 2),
            p::bytes(2, b"devid_bytes"),
            p::bytes(3, b"<online><title>\xe7\x94\xb5\xe8\x84\x91</title><device_name>XiaoeMei</device_name><summary>\xe5\xb7\xb2\xe7\x99\xbb\xe5\xbd\x95 Linux \xe7\x94\xb5\xe8\x84\x91</summary></online>"),
            p::uint(5, 4), // bit 2 = isLocked
            p::uint(7, 0xF274_1D1A),
            p::uint(8, 2),
            p::uint(9, (1 << 11) | (1 << 12)),
            p::bytes(10, b"uuid-123"),
        ])
        .unwrap();
        let resp = p::message(&[p::bytes(1, &base_ok), p::uint(2, 1), p::bytes(3, &dev)]).unwrap();
        let decoded = decode_get_online_info(&resp).unwrap();
        assert_eq!(decoded.online_count, 1);
        assert_eq!(decoded.devices[0].device_name, "电脑");
        assert_eq!(decoded.devices[0].device_host_name.as_deref(), Some("XiaoeMei"));
        assert_eq!(decoded.devices[0].banner_title, "已登录 Linux 电脑");
        assert!(decoded.devices[0].is_locked);
        assert!(decoded.devices[0].show_auto_login);
        assert!(decoded.devices[0].auto_login_enabled);

        // Verify GetProfileResponse decoding (including status / plugin_switch / ext_status / ext_status2)
        let mod_user = p::message(&[
            p::bytes(2, &sk_string("wxid_me").unwrap()),
            p::bytes(3, &sk_string("left").unwrap()),
            p::uint(4, 123456),
            p::bytes(6, &sk_string("17600000056").unwrap()),
            p::uint(7, 0x20 | 0x200),
            p::int32(10, 1),
            p::bytes(11, "浙江".as_bytes()),
            p::bytes(12, "温州".as_bytes()),
            p::uint(16, 0x8000),
            p::uint(25, 0x200),
            p::bytes(27, b"Lx_1056758714"),
        ])
        .unwrap();
        let sns_user = p::message(&[
            p::uint(1, 1),
            p::bytes(2, b"bg_1"),
            p::uint(3, 987654321),
            p::uint(4, 0x200),
            p::uint(5, 72),
        ])
        .unwrap();
        let ext_user = p::message(&[
            p::bytes(1, &sns_user),
            p::bytes(9, b"https://wx.qlogo.cn/big"),
            p::bytes(10, b"https://wx.qlogo.cn/small"),
            p::uint(30, 0x1 | 0x4),
            p::bytes(38, "并亲了一口".as_bytes()),
            p::bytes(49, b"status_1"),
            p::uint(59, 0x20000),
            p::uint(60, 1u64 << 47),
        ])
        .unwrap();
        let prof_resp = p::message(&[
            p::bytes(1, &base_ok),
            p::bytes(2, &mod_user),
            p::bytes(3, &ext_user),
        ])
        .unwrap();
        let prof = decode_get_profile_resp(&prof_resp).unwrap();
        assert_eq!(prof.nickname, "left");
        assert_eq!(prof.sex, 1);
        assert_eq!(prof.province, "浙江");
        assert_eq!(prof.city, "温州");
        assert_eq!(prof.alias, "Lx_1056758714");
        assert_eq!(prof.pat_suffix, "并亲了一口");
        assert_eq!(prof.text_status_id.as_deref(), Some("status_1"));
        assert_eq!(prof.bind_uin, 123456);
        assert_eq!(prof.status, 0x20 | 0x200);
        assert_eq!(prof.plugin_flag, 0x8000);
        assert_eq!(prof.plugin_switch, 0x200);
        assert_eq!(prof.ext_status, 0x1 | 0x4);
        assert_eq!(prof.discovery_page_ctrl_flag, 0x20000);
        assert_eq!(prof.ext_status2, 1u64 << 47);
        assert_eq!(prof.sns_flag, 1);
        assert_eq!(prof.sns_bgimg_id, "bg_1");
        assert_eq!(prof.sns_bgobject_id, 987654321);
        assert_eq!(prof.sns_flag_ex, 0x200);
        assert_eq!(prof.sns_privacy_recent, 72);

        let okret = p::message(&[
            p::uint(1, 1),
            p::bytes(2, "确认在 Mac 上登录".as_bytes()),
            p::bytes(3, "登录".as_bytes()),
            p::bytes(4, "取消".as_bytes()),
            p::bytes(8, "Mac 登录确认".as_bytes()),
            p::bytes(9, "请核对设备".as_bytes()),
        ])
        .unwrap();
        let confirm_resp = p::message(&[
            p::bytes(1, &base_ok),
            p::bytes(2, &okret),
            p::bytes(5, b"MacBook Pro"),
            p::uint(6, 0x18000000),
            p::bytes(8, "开启自动登录".as_bytes()),
            p::uint(9, 1),
        ])
        .unwrap();
        let dec_confirm = decode_ext_device_login_confirm_get_resp(&confirm_resp).unwrap();
        assert!(dec_confirm.ok);
        assert_eq!(dec_confirm.device_name, "MacBook Pro");
        assert_eq!(dec_confirm.title, "Mac 登录确认");
        assert!(dec_confirm.need_show_sync_msg_button);
    }
}
