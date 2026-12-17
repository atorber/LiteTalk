//! Chat & OCR text translation (`GetTransText` CGI 631).

use anyhow::{ensure, Result};
use serde::{Deserialize, Serialize};
use std::borrow::Cow;
use wechat_ext_rpc::{ExtensionRpcSession, ExtensionService, ExtensionServiceRejected};
use wechat_protocol::{protobuf as p, AccountState, MAX_MESSAGE_BYTES};

use crate::pb_helpers::{
    base_req_for, call_cgi_ios_first, check_base_response, opt_i32, opt_str, opt_u32,
    repeated_bytes,
};

pub const GET_TRANS_TEXT_CGI: u16 = 631;
pub const GET_TRANS_TEXT_PATH: &str = "/cgi-bin/micromsg-bin/gettranstext";

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct TranslatedTextItem {
    pub client_msg_id: u32,
    pub translated_text: String,
    pub ret: i32,
    pub brand_wording: Option<String>,
    pub target_lang: String,
    pub can_re_trans: bool,
}

#[derive(Debug, Clone)]
pub struct TranslateTextInput<'a> {
    pub client_msg_id: u32,
    pub text: &'a str,
    pub chat_room_id: Option<&'a str>,
    pub target_lang: &'a str,
    pub scene: u32,
}

pub fn encode_get_trans_text_with_base(
    state: &AccountState,
    items: &[TranslateTextInput<'_>],
    target_lang: &str,
    ios: bool,
) -> Result<Vec<u8>> {
    ensure!(!items.is_empty() && items.len() <= 20, "invalid_translate_batch");
    let trimmed_lang = target_lang.trim();
    ensure!(trimmed_lang.len() <= 16, "invalid_target_lang");
    let mut parts = vec![
        p::bytes(1, &base_req_for(state, ios)?),
        p::uint(2, items.len() as u64),
    ];
    for item in items {
        ensure!(!item.text.trim().is_empty() && item.text.len() <= 16 * 1024, "invalid_translate_text");
        let mut msg_fields = vec![
            p::uint(1, u64::from(item.client_msg_id)),
            p::bytes(2, item.text.as_bytes()),
        ];
        if let Some(room) = item.chat_room_id.filter(|r| !r.is_empty()) {
            msg_fields.push(p::bytes(3, room.as_bytes()));
        }
        // TranslateOrgMsg: tag=4 scene (tag=5 is cookie bytes!)
        msg_fields.push(p::uint(4, u64::from(item.scene)));
        parts.push(p::bytes(3, &p::message(&msg_fields)?));
    }
    if !trimmed_lang.is_empty() {
        parts.push(p::bytes(4, trimmed_lang.as_bytes()));
    }
    p::message(&parts)
}

pub fn encode_get_trans_text(state: &AccountState, items: &[TranslateTextInput<'_>], target_lang: &str) -> Result<Vec<u8>> {
    encode_get_trans_text_with_base(state, items, target_lang, false)
}

pub fn decode_get_trans_text(raw: &[u8], fallback_lang: &str) -> Result<Vec<TranslatedTextItem>> {
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "translate_response_too_large");
    let f = p::decode(raw)?;
    check_base_response(ExtensionService::VoiceTranslate, &f)?;
    let to_lang = opt_str(&f, 4)?.unwrap_or_else(|| fallback_lang.to_owned());
    let mut out = Vec::new();
    for item_bytes in repeated_bytes(&f, 3) {
        let tf = p::decode(item_bytes)?;
        let client_msg_id = opt_u32(&tf, 1)?.unwrap_or(0);
        let translated_text = opt_str(&tf, 2)?.unwrap_or_default();
        let ret = opt_i32(&tf, 3)?.unwrap_or(0);
        let brand_wording = opt_str(&tf, 4)?;
        let can_re_trans = opt_i32(&tf, 6)?.unwrap_or(0) != 0;
        out.push(TranslatedTextItem {
            client_msg_id,
            translated_text,
            ret,
            brand_wording,
            target_lang: to_lang.clone(),
            can_re_trans,
        });
    }
    Ok(out)
}

fn deterministic_client_msg_id(text: &str) -> u32 {
    let mut h: u32 = 2166136261;
    for b in text.as_bytes() {
        h ^= u32::from(*b);
        h = h.wrapping_mul(16777619);
    }
    h.max(1)
}

pub async fn translate_texts_guarded<F: Fn() -> Result<()>>(
    rpc: &ExtensionRpcSession,
    text: &str,
    chat_room_id: Option<&str>,
    target_lang: &str,
    scene: u32,
    client_msg_id: Option<u32>,
    before_submit: F,
) -> Result<TranslatedTextItem> {
    let lang = target_lang.trim();
    let cid = client_msg_id.filter(|&id| id != 0).unwrap_or_else(|| deterministic_client_msg_id(text));
    let items = [TranslateTextInput {
        client_msg_id: cid,
        text,
        chat_room_id,
        target_lang: lang,
        scene,
    }];
    let replies = call_cgi_ios_first(
        rpc,
        |state, ios| {
            Ok((
                GET_TRANS_TEXT_CGI,
                Cow::Borrowed(GET_TRANS_TEXT_PATH),
                encode_get_trans_text_with_base(state, &items, lang, ios)?,
            ))
        },
        |_, raw| decode_get_trans_text(raw, if lang.is_empty() { "zh_CN" } else { lang }),
        before_submit,
    )
    .await?;
    let item = replies
        .iter()
        .find(|r| r.client_msg_id == cid)
        .cloned()
        .or_else(|| replies.into_iter().next())
        .ok_or_else(|| anyhow::anyhow!("translate_empty_reply"))?;
    if item.ret != 0 && item.translated_text.trim().is_empty() {
        return Err(
            anyhow::Error::new(ExtensionServiceRejected::new(ExtensionService::VoiceTranslate, item.ret))
                .context("翻译失败，请检查目标语言或文本长度"),
        );
    }
    Ok(item)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn encodes_and_decodes_translate_roundtrip() {
        let state = crate::pb_helpers::test_account_state();
        let req = encode_get_trans_text(
            &state,
            &[TranslateTextInput {
                client_msg_id: 42,
                text: "Hello",
                chat_room_id: Some("123@chatroom"),
                target_lang: "zh_CN",
                scene: 1,
            }],
            "zh_CN",
        )
        .unwrap();
        let rf = p::decode(&req).unwrap();
        assert_eq!(opt_str(&rf, 4).unwrap().as_deref(), Some("zh_CN"));
        let org = p::decode(p::data(&rf, 3).unwrap()).unwrap();
        assert_eq!(opt_u32(&org, 4).unwrap(), Some(1));
        assert!(p::optional(&org, 5).unwrap().is_none());

        let base_ok = p::message(&[p::int32(1, 0)]).unwrap();
        let item = p::message(&[
            p::uint(1, 42),
            p::bytes(2, "你好".as_bytes()),
            p::int32(3, 0),
            p::bytes(4, "微信翻译".as_bytes()),
        ])
        .unwrap();
        let resp = p::message(&[
            p::bytes(1, &base_ok),
            p::uint(2, 1),
            p::bytes(3, &item),
            p::bytes(4, b"zh_CN"),
        ])
        .unwrap();
        let decoded = decode_get_trans_text(&resp, "zh_CN").unwrap();
        assert_eq!(decoded.len(), 1);
        assert_eq!(decoded[0].translated_text, "你好");
        assert_eq!(decoded[0].brand_wording.as_deref(), Some("微信翻译"));
    }
}
