//! Voice-to-Text (`CheckVoiceTrans` 546 / `UploadVoiceForTrans` 547 / `GetVoiceTransRes` 548).

use anyhow::{ensure, Result};
use serde::{Deserialize, Serialize};
use std::borrow::Cow;
use std::time::Duration;
use wechat_ext_rpc::{ExtensionRpcSession, ExtensionService, ExtensionServiceRejected};
use wechat_protocol::{protobuf as p, AccountState, MAX_MESSAGE_BYTES};

use crate::pb_helpers::{
    base_req_for, check_base_response, opt_bytes, opt_i32, opt_str, opt_u32, IOS_CLIENT_VERSION,
};

pub const CHECK_VOICE_TRANS_CGI: u16 = 546;
pub const CHECK_VOICE_TRANS_PATH: &str = "/cgi-bin/micromsg-bin/checkvoicetrans";
pub const UPLOAD_VOICE_FOR_TRANS_CGI: u16 = 547;
pub const UPLOAD_VOICE_FOR_TRANS_PATH: &str = "/cgi-bin/micromsg-bin/uploadvoicefortrans";
pub const GET_VOICE_TRANS_RES_CGI: u16 = 548;
pub const GET_VOICE_TRANS_RES_PATH: &str = "/cgi-bin/micromsg-bin/getvoicetransres";

const UPLOAD_CHUNK_BYTES: usize = 24 * 1024;
const MAX_POLL_ATTEMPTS: usize = 8;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct VoiceTranscriptResult {
    pub voice_id: String,
    pub text: String,
    pub completed: bool,
    pub status: i32,
}

#[derive(Debug, Clone)]
pub struct VoiceTransInput<'a> {
    pub voice_id: &'a str,
    pub msg_id: u32,
    pub new_msg_id: u64,
    pub from_user: &'a str,
    pub to_user: &'a str,
    pub scene: i32,
    pub sample_rate: i32,
    pub encoded_bytes: Option<&'a [u8]>,
}

fn encode_voice_attr(sample_rate: i32, encoded_bytes: Option<&[u8]>) -> Result<Vec<u8>> {
    // WeChat 8.0.81 VoiceTransHelper:
    // - AMR (#!AMR): fileType=5, encodeType=5, sampleRate=8000, bitsPerSample=16
    // - SILK (#!SILK_V3 / \x02#!SILK_V3): fileType=6, encodeType=6, sampleRate=16000 (or 24000/8000), bitsPerSample=16
    let is_amr = encoded_bytes.is_some_and(|b| b.starts_with(b"#!AMR"));
    let (file_type, encode_type, sr) = if is_amr {
        (5, 5, 8000)
    } else {
        let valid_sr = match sample_rate {
            8000 | 16000 | 24000 => sample_rate,
            _ => 16000,
        };
        (6, 6, valid_sr)
    };
    p::message(&[
        p::int32(1, file_type),
        p::int32(2, encode_type),
        p::int32(3, sr),
        p::int32(4, 16),
    ])
}

pub fn encode_check_voice_trans_with_base(
    state: &AccountState,
    input: &VoiceTransInput<'_>,
    ios: bool,
) -> Result<Vec<u8>> {
    ensure!(!input.voice_id.is_empty() && input.voice_id.len() <= 256, "invalid_voice_id");
    let total_len = input.encoded_bytes.map(|b| b.len() as u32).unwrap_or(0);
    // WeChat 8.0.81 VoiceTranslateMsgMgr: 1=single chat, 2=group chat, 3=official account.
    let scene = if input.scene == 0 { 1 } else { input.scene };
    let mut fields = vec![
        p::bytes(1, &base_req_for(state, ios)?),
        p::bytes(2, input.voice_id.as_bytes()),
        p::uint(3, u64::from(total_len)),
        p::uint(4, u64::from(input.msg_id)),
        p::bytes(5, &encode_voice_attr(input.sample_rate, input.encoded_bytes)?),
        p::uint(6, input.new_msg_id),
        p::int32(7, scene),
    ];
    if !input.from_user.is_empty() {
        fields.push(p::bytes(8, input.from_user.as_bytes()));
    }
    if !input.to_user.is_empty() {
        fields.push(p::bytes(9, input.to_user.as_bytes()));
    }
    p::message(&fields)
}

pub fn encode_check_voice_trans(state: &AccountState, input: &VoiceTransInput<'_>) -> Result<Vec<u8>> {
    encode_check_voice_trans_with_base(state, input, false)
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CheckVoiceReply {
    pub status: i32,
    pub text: String,
    pub end_flag: u32,
    pub upload_start_pos: u32,
    pub upload_total_len: u32,
    pub upload_data_len: u32,
    pub poll_interval_secs: u32,
}

fn decode_trans_res(bytes: &[u8]) -> Result<(u32, String)> {
    let f = p::decode(bytes)?;
    let end_flag = opt_u32(&f, 2)?.unwrap_or(0);
    let text = opt_str(&f, 3)?.unwrap_or_default();
    Ok((end_flag, text))
}

pub fn decode_check_voice_trans(raw: &[u8]) -> Result<CheckVoiceReply> {
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "voice_trans_response_too_large");
    let f = p::decode(raw)?;
    check_base_response(ExtensionService::VoiceTranslate, &f)?;
    let status = opt_i32(&f, 2)?.unwrap_or(0);
    let (end_flag, text) = match opt_bytes(&f, 3)? {
        Some(b) => decode_trans_res(b)?,
        None => (0, String::new()),
    };
    let (upload_total_len, upload_start_pos, upload_data_len) = match opt_bytes(&f, 4)? {
        Some(b) => {
            let uf = p::decode(b)?;
            (
                opt_u32(&uf, 1)?.unwrap_or(0),
                opt_u32(&uf, 2)?.unwrap_or(0),
                opt_u32(&uf, 3)?.unwrap_or(0),
            )
        }
        None => (0, 0, 0),
    };
    let poll_interval_secs = match opt_bytes(&f, 5)? {
        Some(b) => opt_u32(&p::decode(b)?, 1)?.unwrap_or(1),
        None => 1,
    };
    Ok(CheckVoiceReply {
        status,
        text,
        end_flag,
        upload_start_pos,
        upload_total_len,
        upload_data_len,
        poll_interval_secs: poll_interval_secs.clamp(1, 5),
    })
}

pub fn encode_upload_voice_for_trans_with_base(
    state: &AccountState,
    input: &VoiceTransInput<'_>,
    total_len: u32,
    start_pos: u32,
    chunk: &[u8],
    ios: bool,
) -> Result<Vec<u8>> {
    ensure!(!chunk.is_empty() && chunk.len() <= 128 * 1024, "invalid_voice_chunk");
    let upload_ctx = p::message(&[
        p::uint(1, u64::from(total_len)),
        p::uint(2, u64::from(start_pos)),
        p::uint(3, u64::from(chunk.len() as u32)),
    ])?;
    let scene = if input.scene == 0 { 1 } else { input.scene };
    let mut fields = vec![
        p::bytes(1, &base_req_for(state, ios)?),
        p::bytes(2, input.voice_id.as_bytes()),
        p::bytes(3, &encode_voice_attr(input.sample_rate, input.encoded_bytes)?),
        p::bytes(4, &upload_ctx),
        p::bytes(5, &p::buffer(chunk)),
        p::int32(6, scene),
    ];
    if !input.from_user.is_empty() {
        fields.push(p::bytes(7, input.from_user.as_bytes()));
    }
    if !input.to_user.is_empty() {
        fields.push(p::bytes(8, input.to_user.as_bytes()));
    }
    p::message(&fields)
}

pub fn encode_upload_voice_for_trans(
    state: &AccountState,
    input: &VoiceTransInput<'_>,
    total_len: u32,
    start_pos: u32,
    chunk: &[u8],
) -> Result<Vec<u8>> {
    encode_upload_voice_for_trans_with_base(state, input, total_len, start_pos, chunk, false)
}

pub fn encode_get_voice_trans_res_with_base(
    state: &AccountState,
    voice_id: &str,
    ios: bool,
) -> Result<Vec<u8>> {
    ensure!(!voice_id.is_empty() && voice_id.len() <= 256, "invalid_voice_id");
    p::message(&[p::bytes(1, &base_req_for(state, ios)?), p::bytes(2, voice_id.as_bytes())])
}

pub fn encode_get_voice_trans_res(state: &AccountState, voice_id: &str) -> Result<Vec<u8>> {
    encode_get_voice_trans_res_with_base(state, voice_id, false)
}

pub fn decode_get_voice_trans_res(raw: &[u8]) -> Result<(u32, String, u32)> {
    ensure!(raw.len() <= MAX_MESSAGE_BYTES, "voice_trans_response_too_large");
    let f = p::decode(raw)?;
    check_base_response(ExtensionService::VoiceTranslate, &f)?;
    let (end_flag, text) = match opt_bytes(&f, 2)? {
        Some(b) => decode_trans_res(b)?,
        None => (0, String::new()),
    };
    let interval = match opt_bytes(&f, 3)? {
        Some(b) => opt_u32(&p::decode(b)?, 1)?.unwrap_or(1),
        None => 1,
    };
    Ok((end_flag, text, interval.clamp(1, 5)))
}

/// Check, optionally upload SILK payload chunks, and poll for the transcript.
pub async fn transcribe_voice_guarded<F: Fn() -> Result<()>>(
    rpc: &ExtensionRpcSession,
    input: VoiceTransInput<'_>,
    before_submit: F,
) -> Result<VoiceTranscriptResult> {
    if input.encoded_bytes.map_or(true, |b| b.is_empty()) && input.new_msg_id == 0 {
        anyhow::bail!("Voice audio bytes unavailable for server transcription");
    }
    let mut use_ios = true;
    let check = match rpc
        .call_cgi_guarded_with_client_version(
            Some(IOS_CLIENT_VERSION),
            |state| {
                Ok((
                    CHECK_VOICE_TRANS_CGI,
                    Cow::Borrowed(CHECK_VOICE_TRANS_PATH),
                    encode_check_voice_trans_with_base(state, &input, true)?,
                ))
            },
            |_, raw| decode_check_voice_trans(raw),
            &before_submit,
        )
        .await
    {
        Ok(res) => res,
        Err(err)
            if ExtensionServiceRejected::find(&err).is_some()
                && !wechat_ext_rpc::is_session_rejected_any(&err) =>
        {
            use_ios = false;
            rpc.call_cgi_guarded(
                |state| {
                    Ok((
                        CHECK_VOICE_TRANS_CGI,
                        Cow::Borrowed(CHECK_VOICE_TRANS_PATH),
                        encode_check_voice_trans_with_base(state, &input, false)?,
                    ))
                },
                |_, raw| decode_check_voice_trans(raw),
                &before_submit,
            )
            .await?
        }
        Err(err) => return Err(err),
    };
    let cv = use_ios.then_some(IOS_CLIENT_VERSION);

    if check.end_flag != 0 || !check.text.is_empty() {
        return Ok(VoiceTranscriptResult {
            voice_id: input.voice_id.to_owned(),
            text: check.text,
            completed: check.end_flag != 0,
            status: check.status,
        });
    }

    if check.status != 1 {
        if let Some(bytes) = input.encoded_bytes.filter(|b| !b.is_empty()) {
            let total = bytes.len() as u32;
            let chunk_limit = if check.upload_data_len > 0 {
                (check.upload_data_len as usize).clamp(1024, 64 * 1024)
            } else {
                UPLOAD_CHUNK_BYTES
            };
            let mut pos = check.upload_start_pos.min(total) as usize;
            while pos < bytes.len() {
                let end = (pos + chunk_limit).min(bytes.len());
                let chunk = &bytes[pos..end];
                let start_pos = pos as u32;
                let server_next_pos = rpc
                    .call_cgi_guarded_with_client_version(
                        cv,
                        |state| {
                            Ok((
                                UPLOAD_VOICE_FOR_TRANS_CGI,
                                Cow::Borrowed(UPLOAD_VOICE_FOR_TRANS_PATH),
                                encode_upload_voice_for_trans_with_base(
                                    state, &input, total, start_pos, chunk, use_ios,
                                )?,
                            ))
                        },
                        |_, raw| {
                            let f = p::decode(raw)?;
                            check_base_response(ExtensionService::VoiceTranslate, &f)?;
                            let next = opt_bytes(&f, 2)?
                                .and_then(|b| p::decode(b).ok())
                                .and_then(|uf| opt_u32(&uf, 2).ok().flatten());
                            Ok(next)
                        },
                        &before_submit,
                    )
                    .await?;
                let next_pos = server_next_pos
                    .map(|p| p as usize)
                    .filter(|&p| p > pos && p <= bytes.len())
                    .unwrap_or(end);
                pos = next_pos;
            }
        }
    }

    let mut interval = check.poll_interval_secs;
    let mut latest = String::new();
    let max_attempts = if check.status != 1 && input.encoded_bytes.map_or(true, |b| b.is_empty()) {
        4
    } else {
        MAX_POLL_ATTEMPTS
    };
    for attempt in 0..max_attempts {
        let delay = match attempt {
            0 => Duration::from_millis(300),
            1 => Duration::from_millis(500),
            2 => Duration::from_millis(800),
            _ => Duration::from_secs(u64::from(interval.clamp(1, 2))),
        };
        tokio::time::sleep(delay).await;
        let (end_flag, text, next_interval) = rpc
            .call_cgi_guarded_with_client_version(
                cv,
                |state| {
                    Ok((
                        GET_VOICE_TRANS_RES_CGI,
                        Cow::Borrowed(GET_VOICE_TRANS_RES_PATH),
                        encode_get_voice_trans_res_with_base(state, input.voice_id, use_ios)?,
                    ))
                },
                |_, raw| decode_get_voice_trans_res(raw),
                &before_submit,
            )
            .await?;
        if !text.is_empty() {
            latest = text;
        }
        if end_flag != 0 {
            return Ok(VoiceTranscriptResult {
                voice_id: input.voice_id.to_owned(),
                text: latest,
                completed: true,
                status: 0,
            });
        }
        interval = next_interval;
    }

    Ok(VoiceTranscriptResult {
        voice_id: input.voice_id.to_owned(),
        text: latest,
        completed: false,
        status: check.status,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn encodes_and_decodes_voice_trans_roundtrip() {
        let state = crate::pb_helpers::test_account_state();
        let req = encode_check_voice_trans(
            &state,
            &VoiceTransInput {
                voice_id: "voice-123",
                msg_id: 7,
                new_msg_id: 999,
                from_user: "wxid_a",
                to_user: "wxid_b",
                scene: 1,
                sample_rate: 24000,
                encoded_bytes: Some(&[1, 2, 3, 4]),
            },
        )
        .unwrap();
        let f = p::decode(&req).unwrap();
        assert_eq!(opt_str(&f, 2).unwrap().as_deref(), Some("voice-123"));
        assert_eq!(opt_u32(&f, 3).unwrap(), Some(4));
        assert_eq!(opt_i32(&f, 7).unwrap(), Some(1));
        let attr = p::decode(opt_bytes(&f, 5).unwrap().unwrap()).unwrap();
        assert_eq!(opt_u32(&attr, 1).unwrap(), Some(6));
        assert_eq!(opt_u32(&attr, 2).unwrap(), Some(6));
        assert_eq!(opt_u32(&attr, 3).unwrap(), Some(24000));

        let scene0 = encode_check_voice_trans(
            &state,
            &VoiceTransInput {
                voice_id: "voice-s0",
                msg_id: 1,
                new_msg_id: 2,
                from_user: "wxid_a",
                to_user: "wxid_b",
                scene: 0,
                sample_rate: 16000,
                encoded_bytes: None,
            },
        )
        .unwrap();
        assert_eq!(opt_i32(&p::decode(&scene0).unwrap(), 7).unwrap(), Some(1));

        let scene2 = encode_check_voice_trans(
            &state,
            &VoiceTransInput {
                voice_id: "voice-s2",
                msg_id: 1,
                new_msg_id: 2,
                from_user: "wxid_a",
                to_user: "123@chatroom",
                scene: 2,
                sample_rate: 16000,
                encoded_bytes: None,
            },
        )
        .unwrap();
        assert_eq!(opt_i32(&p::decode(&scene2).unwrap(), 7).unwrap(), Some(2));

        let amr_attr = p::decode(&encode_voice_attr(16000, Some(b"#!AMR\n123")).unwrap()).unwrap();
        assert_eq!(opt_u32(&amr_attr, 1).unwrap(), Some(5));
        assert_eq!(opt_u32(&amr_attr, 2).unwrap(), Some(5));
        assert_eq!(opt_u32(&amr_attr, 3).unwrap(), Some(8000));

        let base_ok = p::message(&[p::int32(1, 0)]).unwrap();
        let trans_res = p::message(&[p::uint(1, 1), p::uint(2, 1), p::bytes(3, b"hello world")]).unwrap();
        let raw_resp = p::message(&[p::bytes(1, &base_ok), p::uint(2, 0), p::bytes(3, &trans_res)]).unwrap();
        let decoded = decode_check_voice_trans(&raw_resp).unwrap();
        assert_eq!(decoded.text, "hello world");
        assert_eq!(decoded.end_flag, 1);
    }
}
