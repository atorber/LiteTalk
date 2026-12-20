//! Transfer (tenpay) compatibility for custom signing keys.
//! Transfer signing (`WCPaySign`) uses `DEFAULT_WCPAY_SIGN_KEY` by default unless overridden.
use anyhow::{bail, ensure, Result};
use des::cipher::{BlockEncrypt, KeyInit};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::borrow::Cow;
use wechat_ext_rpc::{ExtensionRpcSession, ExtensionService, ExtensionServiceRejected};
use wechat_protocol::{protobuf as p, wire, AccountState};
use zeroize::Zeroizing;

pub const DEFAULT_WCPAY_SIGN_KEY: &str = "3ECA2F6FFA6D4952ABBACA5A7B067D23";

const MAX_BODY: usize = 256 * 1024;

/// URL-encode one form parameter value (`application/x-www-form-urlencoded` / RFC 3986 unreserved).
fn url_encode(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    for byte in input.bytes() {
        match byte {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(byte as char);
            }
            _ => {
                out.push('%');
                out.push(char::from(b"0123456789ABCDEF"[(byte >> 4) as usize]));
                out.push(char::from(b"0123456789ABCDEF"[(byte & 0xF) as usize]));
            }
        }
    }
    out
}

fn form_query(pairs: &[(&str, &str)]) -> String {
    pairs
        .iter()
        .map(|(k, v)| format!("{}={}", url_encode(k), url_encode(v)))
        .collect::<Vec<_>>()
        .join("&")
}

/// Decoded `RetText` JSON from `TenPayResponse`.
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct PaymentJsonReply {
    pub service_code: i32,
    pub json: Value,
}

fn encode_pay_req(state: &AccountState, cgi_cmd: u32, req_text: &str) -> Result<Vec<u8>> {
    ensure!(req_text.len() <= 32 * 1024, "payment_request_too_large");
    let base = wire::base_request(&state.device, state.uin, 0)?;
    let sk_buf = p::message(&[
        p::uint(1, req_text.len() as u64),
        p::bytes(2, req_text.as_bytes()),
    ])?;
    let body = p::message(&[
        p::bytes(1, &base),
        p::uint(2, u64::from(cgi_cmd)),
        p::uint(3, 1),
        p::bytes(4, &sk_buf),
    ])?;
    ensure!(body.len() <= MAX_BODY, "payment_body_too_large");
    Ok(body)
}

fn decode_pay_res(raw: &[u8]) -> Result<PaymentJsonReply> {
    ensure!(raw.len() <= MAX_BODY, "payment_response_too_large");
    let fields = p::decode(raw)?;
    let service_code = p::base_code(&fields)?;
    ExtensionServiceRejected::check(ExtensionService::NativeEnvelope, service_code)?;
    let ret_bytes: Vec<u8> = p::optional_data(&fields, 2)?
        .and_then(|buf| p::decode(buf).ok())
        .and_then(|ret_buf| {
            p::optional_data(&ret_buf, 2)
                .ok()
                .flatten()
                .map(|b| b.to_vec())
        })
        .unwrap_or_default();
    let plat_ret = match p::optional(&fields, 3)? {
        Some(p::Value::Varint(v)) => *v as i32,
        _ => 0,
    };
    let plat_msg = p::optional_data(&fields, 4)?
        .and_then(|b| std::str::from_utf8(b).ok())
        .unwrap_or("")
        .to_owned();
    let error_type = match p::optional(&fields, 6)? {
        Some(p::Value::Varint(v)) => *v as i32,
        _ => 0,
    };
    let error_msg = p::optional_data(&fields, 7)?
        .and_then(|b| std::str::from_utf8(b).ok())
        .unwrap_or("")
        .to_owned();
    let json = if ret_bytes.is_empty() {
        let code = if plat_ret != 0 { plat_ret } else { error_type };
        let msg = if !plat_msg.is_empty() {
            plat_msg
        } else {
            error_msg
        };
        if code != 0 || !msg.is_empty() {
            serde_json::json!({ "retcode": code, "retmsg": msg })
        } else {
            Value::Object(Default::default())
        }
    } else if let Ok(parsed) = serde_json::from_slice::<Value>(&ret_bytes) {
        parsed
    } else {
        let text = String::from_utf8_lossy(&ret_bytes).into_owned();
        let fallback_msg = if !plat_msg.is_empty() {
            plat_msg
        } else {
            error_msg
        };
        serde_json::json!({ "retcode": plat_ret, "retmsg": if text.is_empty() { fallback_msg } else { text } })
    };
    Ok(PaymentJsonReply { service_code, json })
}

/// Build `TenPayRequest` for `/cgi-bin/micromsg-bin/tenpay` (CGI 385, CgiCmd 84 = query).
pub fn tenpay_transfer_query_request(
    state: &AccountState,
    trans_id: &str,
    invalid_time: u64,
    group_username: Option<&str>,
    transfer_attach: Option<&str>,
    signing_key_hex: &str,
) -> Result<Vec<u8>> {
    let invalid_s = (invalid_time > 0).then(|| invalid_time.to_string());
    let mut pairs = vec![("trans_id", trans_id)];
    if let Some(inv) = invalid_s.as_deref() {
        pairs.push(("invalid_time", inv));
    }
    if let Some(group) = group_username.filter(|g| !g.is_empty()) {
        pairs.push(("group_username", group));
    }
    if let Some(attach) = transfer_attach.filter(|a| !a.is_empty()) {
        pairs.push(("transfer_attach", attach));
    }
    pairs.retain(|(k, v)| !k.is_empty() && !v.is_empty());
    pairs.sort_by_key(|(k, _)| *k);
    let unsigned = form_query(&pairs);
    let sign = wcpay_sign(&unsigned, signing_key_hex)?;
    let signed = format!("{unsigned}&WCPaySign={sign}");
    encode_pay_req(state, 84, &signed)
}

/// Transfer action operation (`confirm` = accept, `refuse` = return).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum TransferActionOp {
    Confirm,
    Refuse,
}

/// Build `TenPayRequest` for `/cgi-bin/micromsg-bin/tenpay` (CGI 385, CgiCmd 85 = confirm/refuse).
#[allow(clippy::too_many_arguments)]
pub fn tenpay_transfer_action_request(
    state: &AccountState,
    trans_id: &str,
    invalid_time: u64,
    self_username: &str,
    group_username: Option<&str>,
    transfer_attach: Option<&str>,
    op: TransferActionOp,
    signing_key_hex: &str,
) -> Result<Vec<u8>> {
    let invalid_s = (invalid_time > 0).then(|| invalid_time.to_string());
    let op_str = match op {
        TransferActionOp::Confirm => "confirm",
        TransferActionOp::Refuse => "refuse",
    };
    let mut pairs = vec![
        ("trans_id", trans_id),
        ("username", self_username),
        ("op", op_str),
    ];
    if let Some(inv) = invalid_s.as_deref() {
        pairs.push(("invalid_time", inv));
    }
    if let Some(group) = group_username.filter(|g| !g.is_empty()) {
        pairs.push(("group_username", group));
    }
    if op == TransferActionOp::Confirm {
        if let Some(attach) = transfer_attach.filter(|a| !a.is_empty()) {
            pairs.push(("transfer_attach", attach));
        }
    }
    pairs.retain(|(k, v)| !k.is_empty() && !v.is_empty());
    pairs.sort_by_key(|(k, _)| *k);
    let unsigned = form_query(&pairs);
    let sign = wcpay_sign(&unsigned, signing_key_hex)?;
    let signed = format!("{unsigned}&WCPaySign={sign}");
    encode_pay_req(state, 85, &signed)
}

pub fn decode_tenpay_response(raw: &[u8]) -> Result<PaymentJsonReply> {
    decode_pay_res(raw)
}

/// Compute `WCPaySign`: uppercase hex MD5 of `params`, encrypted with 2-key 3DES-EDE-ECB
/// using the 32-hex (16-byte) key, formatted as 64 uppercase hex chars.
pub fn wcpay_sign(params: &str, key_hex: &str) -> Result<String> {
    let key_hex = key_hex.trim();
    if key_hex.is_empty() {
        bail!("signing_key_not_configured");
    }
    ensure!(
        key_hex.len() == 32 && key_hex.bytes().all(|b| b.is_ascii_hexdigit()),
        "invalid_signing_key"
    );
    // The standard path belongs to NativeClient. The protocol's signing
    // helper is private and fixed-key; use its same EDE2 backend only for
    // the explicitly configured key. Never pad the 32-byte hex digest.
    let mut key = Zeroizing::new([0u8; 16]);
    hex::decode_to_slice(key_hex, &mut *key)?;
    let cipher =
        des::TdesEde2::new_from_slice(&*key).map_err(|_| anyhow::anyhow!("invalid_signing_key"))?;
    let mut blocks =
        hex::encode_upper(wechat_protocol::crypto::md5(params.as_bytes())).into_bytes();
    for block in blocks.chunks_exact_mut(8) {
        cipher.encrypt_block(block.into());
    }
    Ok(hex::encode_upper(blocks))
}

// Upstream's raw status decoder is private. Only the explicit iOS key
// path needs this adapter; never trust a server-supplied pay_sub_type.
fn custom_transfer_state(json: &Value) -> wechat_protocol::payments::TransferState {
    use wechat_protocol::payments::TransferState::*;
    let status = &json["trans_status"];
    match status.as_u64().or_else(|| status.as_str()?.parse().ok()) {
        Some(2000) => Pending,
        Some(2001) => Accepted,
        Some(2002) => Refused,
        Some(2003) => Expired,
        Some(2004) => AcceptedDelayed,
        Some(2005) => Closed,
        _ => Unknown,
    }
}

/// Guarded payment RPC client backed by [`ExtensionRpcSession`].
pub struct PaymentRpcClient<'a> {
    rpc: &'a ExtensionRpcSession,
}

impl<'a> PaymentRpcClient<'a> {
    pub fn new(rpc: &'a ExtensionRpcSession) -> Self {
        Self { rpc }
    }

    async fn payment_rpc_guarded<F>(
        &self,
        cgi: u16,
        path: &'static str,
        build: impl FnOnce(&AccountState) -> Result<Vec<u8>>,
        before_submit: F,
    ) -> Result<PaymentJsonReply>
    where
        F: FnOnce() -> Result<()>,
    {
        self.rpc
            .call_cgi_guarded(
                move |state| Ok((cgi, Cow::Borrowed(path), build(state)?)),
                move |_, reply| decode_pay_res(reply),
                before_submit,
            )
            .await
    }

    /// Select the implementation before admission. Never retry a write using
    /// another implementation, including after an ambiguous network result.
    pub async fn guarded_transfer<F: FnOnce() -> Result<()>>(
        &self,
        transfer: wechat_protocol::payments::TransferRef,
        op: Option<TransferActionOp>,
        signing_key: &str,
        before_submit: F,
    ) -> Result<PaymentJsonReply> {
        use wechat_protocol::payments::TransferAction;
        transfer.validate()?;
        if !signing_key.eq_ignore_ascii_case(DEFAULT_WCPAY_SIGN_KEY) {
            // The upstream client does not take an explicit, non-default iOS key.
            let chat = transfer.chat.as_str();
            let group =
                (chat.ends_with("@chatroom") || chat.ends_with("@im.chatroom")).then_some(chat);
            let mut reply = self
                .payment_rpc_guarded(
                    385,
                    "/cgi-bin/micromsg-bin/tenpay",
                    |state| match op {
                        None => tenpay_transfer_query_request(
                            state,
                            &transfer.transfer_id,
                            transfer.invalid_time,
                            group,
                            transfer.attach.as_deref(),
                            signing_key,
                        ),
                        Some(action) => tenpay_transfer_action_request(
                            state,
                            &transfer.transfer_id,
                            transfer.invalid_time,
                            &state.own_username,
                            group,
                            transfer.attach.as_deref(),
                            action,
                            signing_key,
                        ),
                    },
                    before_submit,
                )
                .await?;
            if op.is_none() && reply.json.is_object() {
                reply.json["pay_sub_type"] = if reply.service_code == 0 {
                    custom_transfer_state(&reply.json).pay_sub_type().into()
                } else {
                    Value::Null
                };
            }
            return Ok(reply);
        }
        self.rpc
            .run_guarded(before_submit, |client| async move {
                let mut json = serde_json::json!({});
                let result = if let Some(action) = op {
                    let action = match action {
                        TransferActionOp::Confirm => TransferAction::Accept,
                        TransferActionOp::Refuse => TransferAction::Refuse,
                    };
                    client.act_on_transfer(&transfer, action).await?.result
                } else {
                    let query = client.query_transfer(&transfer).await?;
                    if query.succeeded() {
                        json["trans_status"] = query.status_code.into();
                        json["pay_sub_type"] = query.state.pay_sub_type().into();
                        json["fee"] = query.fee.into();
                        json["modify_time"] = query.modified_at.into();
                    }
                    query.result
                };
                let code = if result.succeeded() {
                    0
                } else if result.service_code != 0 {
                    result.service_code
                } else {
                    result
                        .retcode
                        .parse::<i32>()
                        .ok()
                        .filter(|code| *code != 0)
                        .unwrap_or(-1)
                };
                json["retcode"] = code.into();
                json["retmsg"] = if result.error_message.is_empty() {
                    result.retmsg
                } else {
                    result.error_message
                }
                .into();
                Ok(PaymentJsonReply {
                    service_code: result.service_code,
                    json,
                })
            })
            .await
    }

    pub async fn guarded_group_aa_detail<F: FnOnce() -> Result<()>>(
        &self,
        bill_no: &str,
        group_id: &str,
        scene: u32,
        sign: Option<&str>,
        ver: Option<u32>,
        before_submit: F,
    ) -> Result<GroupAADetailReply> {
        let bill = bill_no.trim().to_owned();
        let group = group_id.trim().to_owned();
        let sign_owned = sign.map(|s| s.trim().to_owned()).filter(|s| !s.is_empty());
        ensure!(!bill.is_empty() && bill.len() <= 256, "invalid_aa_bill_no");
        ensure!(!group.is_empty() && group.len() <= 256, "invalid_aa_group_id");
        self.rpc
            .call_cgi_guarded(
                |state| {
                    let body = encode_aa_query_detail_req(
                        state,
                        &bill,
                        &group,
                        scene,
                        sign_owned.as_deref(),
                        ver,
                    )?;
                    Ok((
                        GROUP_AA_QUERY_DETAIL_CGI,
                        Cow::Borrowed(GROUP_AA_QUERY_DETAIL_PATH),
                        body,
                    ))
                },
                |_state, raw| decode_aa_query_detail_res(raw),
                before_submit,
            )
            .await
    }
}

pub const GROUP_AA_QUERY_DETAIL_CGI: u16 = 1695;
pub const GROUP_AA_QUERY_DETAIL_PATH: &str = "/cgi-bin/mmpay-bin/newaaquerydetail";

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct GroupAAPayerItem {
    pub payer_username: String,
    pub total_pay_amount: u64,
    pub refund_amount: u64,
    pub pay_state: u32,
    pub pay_reason: String,
    pub solitaire_content: String,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct GroupAADetailReply {
    pub retcode: i32,
    pub retmsg: String,
    pub bill_no: String,
    pub title: String,
    pub aa_type: u32,
    pub launcher_username: String,
    pub launcher_real_name: String,
    pub plan_amount: u64,
    pub plan_num: u32,
    pub paid_amount: u64,
    pub paid_num: u32,
    pub state: u32,
    pub overtime_days: u32,
    pub is_launcher: u32,
    pub role: u32,
    pub role_state: u32,
    pub role_total_amount: u64,
    pub role_finish_amount: u64,
    pub role_refund_amount: u64,
    pub out_trade_no: String,
    pub payers: Vec<GroupAAPayerItem>,
}

fn pb_opt_bytes<'a>(fields: &'a [p::Field], number: u32) -> Option<&'a [u8]> {
    fields.iter().rev().find_map(|f| match (f.number == number, &f.value) {
        (true, p::Value::Bytes(b)) => Some(b.as_slice()),
        _ => None,
    })
}

fn pb_opt_str(fields: &[p::Field], number: u32) -> String {
    pb_opt_bytes(fields, number)
        .and_then(|b| std::str::from_utf8(b).ok())
        .map(str::trim)
        .unwrap_or("")
        .to_owned()
}

fn pb_opt_u64(fields: &[p::Field], number: u32) -> u64 {
    fields
        .iter()
        .rev()
        .find_map(|f| match (f.number == number, &f.value) {
            (true, p::Value::Varint(v)) => Some(*v),
            _ => None,
        })
        .unwrap_or(0)
}

pub fn encode_aa_query_detail_req(
    state: &AccountState,
    bill_no: &str,
    group_id: &str,
    scene: u32,
    sign: Option<&str>,
    ver: Option<u32>,
) -> Result<Vec<u8>> {
    let base = wire::base_request(&state.device, state.uin, 0)?;
    let mut fields = vec![
        p::bytes(1, &base),
        p::bytes(2, bill_no.as_bytes()),
        p::uint(3, u64::from(scene.max(1))),
        p::bytes(4, group_id.as_bytes()),
    ];
    if let Some(sign) = sign.filter(|s| !s.is_empty()) {
        fields.push(p::bytes(5, sign.as_bytes()));
    }
    if let Some(ver) = ver.filter(|&v| v > 0) {
        fields.push(p::uint(6, u64::from(ver)));
    }
    p::message(&fields)
}

pub fn decode_aa_query_detail_res(raw: &[u8]) -> Result<GroupAADetailReply> {
    ensure!(raw.len() <= MAX_BODY, "aa_detail_response_too_large");
    let f = p::decode(raw)?;
    let service_code = p::base_code(&f)?;
    ExtensionServiceRejected::check(ExtensionService::NativeEnvelope, service_code)?;
    let retcode = pb_opt_u64(&f, 2) as i32;
    let retmsg = pb_opt_str(&f, 3);
    let payers = f
        .iter()
        .filter(|field| field.number == 22)
        .filter_map(|field| match &field.value {
            p::Value::Bytes(b) => p::decode(b).ok(),
            _ => None,
        })
        .map(|pf| GroupAAPayerItem {
            payer_username: pb_opt_str(&pf, 1),
            total_pay_amount: pb_opt_u64(&pf, 2),
            refund_amount: pb_opt_u64(&pf, 3),
            pay_state: pb_opt_u64(&pf, 4) as u32,
            pay_reason: pb_opt_str(&pf, 5),
            solitaire_content: pb_opt_str(&pf, 6),
        })
        .collect();
    Ok(GroupAADetailReply {
        retcode,
        retmsg,
        bill_no: pb_opt_str(&f, 4),
        title: pb_opt_str(&f, 5),
        aa_type: pb_opt_u64(&f, 6) as u32,
        launcher_username: pb_opt_str(&f, 7),
        plan_amount: pb_opt_u64(&f, 8),
        plan_num: pb_opt_u64(&f, 9) as u32,
        paid_amount: pb_opt_u64(&f, 10),
        paid_num: pb_opt_u64(&f, 11) as u32,
        state: pb_opt_u64(&f, 12) as u32,
        overtime_days: pb_opt_u64(&f, 13) as u32,
        is_launcher: pb_opt_u64(&f, 14) as u32,
        role: pb_opt_u64(&f, 15) as u32,
        role_state: pb_opt_u64(&f, 16) as u32,
        role_total_amount: pb_opt_u64(&f, 17),
        role_finish_amount: pb_opt_u64(&f, 18),
        role_refund_amount: pb_opt_u64(&f, 19),
        out_trade_no: pb_opt_str(&f, 21),
        payers,
        launcher_real_name: pb_opt_str(&f, 29),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn custom_sign_matches_independent_ede2_no_padding_vector() {
        // Synthetic key; fixture generated with OpenSSL from the uppercase
        // MD5 text. A round trip alone would not detect an encoding change.
        let signature = "3D84175FC63760A46F47287D3ACA0EA736D22903E97626F942B4E340240D17A1";
        for key in [
            "0123456789abcdeffedcba9876543210",
            "0123456789ABCDEFFEDCBA9876543210",
        ] {
            assert_eq!(wcpay_sign("a=1&b=2", key).unwrap(), signature);
        }
        assert!(wcpay_sign("a=1&b=2", "0123456789abcdeffedcba987654321x").is_err());
    }

    #[test]
    fn wcpay_sign_requires_valid_key_and_produces_64_upper_hex() {
        assert!(wcpay_sign("a=1&b=2", "").is_err());
        assert!(wcpay_sign("a=1&b=2", "short").is_err());
        let sig = wcpay_sign("a=1&b=2", DEFAULT_WCPAY_SIGN_KEY).unwrap();
        assert_eq!(sig.len(), 64);
        assert!(sig.bytes().all(|b| matches!(b, b'0'..=b'9' | b'A'..=b'F')));
    }

    fn fixture_state() -> AccountState {
        AccountState {
            schema: 1,
            device: wechat_protocol::DeviceProfile {
                device_id: vec![b'A'; 16],
                device_type: "synthetic-device".into(),
                client_version: -227271398,
            },
            uin: 1,
            own_username: "wxid_self".into(),
            cookie: vec![],
            session_key: vec![1; 16],
            request_key: vec![2; 24],
            response_key: vec![3; 24],
            auto_auth_key: vec![],
            key_info: vec![],
            database_password: vec![],
            auth_snapshot: wechat_protocol::AuthSnapshot::default(),
            long_host: "long.weixin.qq.com".into(),
            short_host: "szshort.weixin.qq.com".into(),
        }
    }

    #[test]
    fn ios_custom_query_projects_upstream_transfer_subtypes() {
        for (code, subtype) in [
            (2000, 1),
            (2001, 3),
            (2002, 4),
            (2003, 2),
            (2004, 5),
            (2005, 6),
            (9999, 0),
        ] {
            for status in [serde_json::json!(code), serde_json::json!(code.to_string())] {
                let json = serde_json::json!({"trans_status":status, "pay_sub_type":99});
                assert_eq!(custom_transfer_state(&json).pay_sub_type(), subtype);
            }
        }
    }

    #[test]
    fn tenpay_transfer_requests_sort_params_alphabetically_before_signing() {
        let state = fixture_state();
        let q = tenpay_transfer_query_request(
            &state,
            "tf_200",
            1_700_000_000,
            None,
            None,
            DEFAULT_WCPAY_SIGN_KEY,
        )
        .unwrap();
        let fields = p::decode(&q).unwrap();
        assert_eq!(p::scalar(&fields, 2).unwrap(), 84);
        let sk_buf = p::decode(p::data(&fields, 4).unwrap()).unwrap();
        let req_text = std::str::from_utf8(p::data(&sk_buf, 2).unwrap()).unwrap();
        assert!(req_text.starts_with("invalid_time=1700000000&trans_id=tf_200&WCPaySign="));

        let a = tenpay_transfer_action_request(
            &state,
            "tf_200",
            1_700_000_000,
            "wxid_self",
            Some("12345@chatroom"),
            Some("att_1"),
            TransferActionOp::Confirm,
            DEFAULT_WCPAY_SIGN_KEY,
        )
        .unwrap();
        let a_fields = p::decode(&a).unwrap();
        assert_eq!(p::scalar(&a_fields, 2).unwrap(), 85);
        let a_buf = p::decode(p::data(&a_fields, 4).unwrap()).unwrap();
        let a_text = std::str::from_utf8(p::data(&a_buf, 2).unwrap()).unwrap();
        assert!(a_text.starts_with(
            "group_username=12345%40chatroom&invalid_time=1700000000&op=confirm&trans_id=tf_200&transfer_attach=att_1&username=wxid_self&WCPaySign="
        ));
    }
}
