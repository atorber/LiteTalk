//! Account-scoped upstream group operations with additional iOS QR presentation fields.
use anyhow::{ensure, Result};
use serde::{Deserialize, Serialize};
use wechat_ext_rpc::ExtensionRpcSession;
use wechat_protocol::{
    self as protocol, protobuf as p, ContactRecord, GroupMutation, GroupRpc, MAX_MESSAGE_BYTES,
};

const MAX_QR_IMAGE_BYTES: usize = 2 * 1024 * 1024;
const CONTACT_FLAG_SAVED: u32 = 0x1;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct GroupQrCode {
    pub image_bytes: Vec<u8>,
    pub style: u32,
    pub footer_wording: Option<String>,
    pub revoke_id: Option<String>,
    pub revoke_wording: Option<String>,
}

fn optional_utf8(fields: &[p::Field], number: u32) -> Result<Option<String>> {
    Ok(p::optional_data(fields, number)?
        .and_then(|bytes| std::str::from_utf8(bytes).ok())
        .map(str::trim)
        .filter(|s| !s.is_empty() && s.len() <= 1024)
        .map(str::to_owned))
}

fn decode_get_qrcode_response(raw: &[u8]) -> Result<GroupQrCode> {
    ensure!(
        raw.len() <= MAX_MESSAGE_BYTES,
        "Group QR response exceeds bound"
    );
    let image_bytes = protocol::decode_group_qr_code(raw)?.image;
    ensure!(
        !image_bytes.is_empty() && image_bytes.len() <= MAX_QR_IMAGE_BYTES,
        "Invalid QRCode image size"
    );
    let f = p::decode(raw)?;
    let style = match p::optional(&f, 5)? {
        Some(p::Value::Varint(v)) => u32::try_from(*v).unwrap_or(0),
        _ => 0,
    };

    Ok(GroupQrCode {
        image_bytes,
        style,
        footer_wording: optional_utf8(&f, 6)?,
        revoke_id: optional_utf8(&f, 7)?,
        revoke_wording: optional_utf8(&f, 8)?,
    })
}

/// Fetch a group's QR code via CGI 168 `/cgi-bin/micromsg-bin/getqrcode`.
pub async fn fetch_group_qrcode_guarded<F>(
    rpc: &ExtensionRpcSession,
    room: &str,
    before_submit: F,
) -> Result<GroupQrCode>
where
    F: FnOnce() -> Result<()>,
{
    let raw = rpc
        .run_guarded(before_submit, |client| async move {
            client.group_qr_code_raw(room).await
        })
        .await?;
    decode_get_qrcode_response(&raw)
}

async fn submit<F: FnOnce() -> Result<()>>(
    rpc: &ExtensionRpcSession,
    request: GroupRpc,
    before_submit: F,
) -> Result<protocol::GroupMutationReply> {
    rpc.run_guarded(before_submit, |client| async move {
        let raw = client.group_mutation_raw(&request).await?;
        ensure!(
            raw.len() <= MAX_MESSAGE_BYTES,
            "Group response exceeds bound"
        );
        protocol::decode_group_mutation(&request, &raw, &[])
    })
    .await
}

/// Inspect bit 0 (`0x1` saved to contacts) on a `@chatroom` `ContactRecord`.
pub fn is_group_saved_to_contacts(record: &ContactRecord) -> Option<bool> {
    if !record.username.ends_with("@chatroom")
        || !crate::peer_identity::is_group_peer(&record.username)
    {
        return None;
    }
    let flags = crate::contact_ops::primary_flags_covering(record, CONTACT_FLAG_SAVED)?;
    Some(flags & CONTACT_FLAG_SAVED != 0)
}

pub async fn set_group_remark_guarded<F: FnOnce() -> Result<()>>(
    rpc: &ExtensionRpcSession,
    record: &ContactRecord,
    remark: &str,
    before_submit: F,
) -> Result<()> {
    let action = GroupMutation::Remark {
        group_id: record.username.clone(),
        remark: remark.into(),
    };
    submit_contact(rpc, record, action, before_submit).await
}

pub async fn set_group_saved_to_contacts_guarded<F: FnOnce() -> Result<()>>(
    rpc: &ExtensionRpcSession,
    record: &ContactRecord,
    saved: bool,
    before_submit: F,
) -> Result<()> {
    let action = GroupMutation::SaveToContacts {
        group_id: record.username.clone(),
        saved,
    };
    submit_contact(rpc, record, action, before_submit).await
}

async fn submit_contact<F: FnOnce() -> Result<()>>(
    rpc: &ExtensionRpcSession,
    record: &ContactRecord,
    action: GroupMutation,
    before_submit: F,
) -> Result<()> {
    let request = protocol::group_contact_request(record, &action)?;
    let reply = submit(rpc, request, before_submit).await?;
    ensure!(
        reply.accepted && !reply.uncertain,
        "Group contact update not confirmed"
    );
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sk_string(value: &str) -> Result<Vec<u8>> {
        p::message(&[p::bytes(1, value.as_bytes())])
    }

    fn sample_room_record(bit_val: u32, remark: &str) -> ContactRecord {
        let raw = [
            p::bytes(1, &sk_string("123456@chatroom").unwrap()),
            p::bytes(2, &sk_string("财务工作群").unwrap()),
            p::bytes(3, &sk_string("").unwrap()),
            p::bytes(4, &sk_string("").unwrap()),
            p::uint(5, 0),
            p::bytes(6, &p::uint(1, 0)),
            p::uint(7, u32::MAX.into()),
            p::uint(8, bit_val.into()),
            p::uint(9, 0),
            p::bytes(10, &sk_string(remark).unwrap()),
            p::bytes(11, &sk_string("").unwrap()),
            p::bytes(12, &sk_string("").unwrap()),
            p::uint(13, 0),
            p::uint(14, 0),
            p::uint(82, u64::MAX),
            p::uint(83, 0),
        ]
        .concat();
        ContactRecord {
            username: "123456@chatroom".into(),
            nickname: Some("财务工作群".into()),
            remark: (!remark.is_empty()).then(|| remark.into()),
            alias: None,
            large_avatar_url: None,
            small_avatar_url: None,
            raw,
        }
    }

    #[test]
    fn decodes_get_qrcode_response() {
        let base_ok = p::message(&[p::uint(1, 0)]).unwrap();
        let qr_buf = p::message(&[p::uint(1, 4), p::bytes(2, b"\x89PNG")]).unwrap();
        let resp = p::message(&[
            p::bytes(1, &base_ok),
            p::bytes(2, &qr_buf),
            p::uint(5, 0),
            p::bytes(6, "该二维码7天内有效，重新进入将更新".as_bytes()),
        ])
        .unwrap();
        let decoded = decode_get_qrcode_response(&resp).unwrap();
        assert_eq!(decoded.image_bytes, b"\x89PNG");
        assert_eq!(
            decoded.footer_wording.as_deref(),
            Some("该二维码7天内有效，重新进入将更新")
        );
    }

    #[test]
    fn sparse_record_cannot_authorize_a_group_write() {
        let mut rec = sample_room_record(2, "");
        rec.raw = p::bytes(1, &sk_string(&rec.username).unwrap());
        assert!(protocol::group_contact_request(
            &rec,
            &GroupMutation::SaveToContacts {
                group_id: rec.username.clone(),
                saved: true
            }
        )
        .is_err());
    }

    #[test]
    fn group_saved_bit_needs_identity_mask_and_uncontrolled_snapshot() {
        let mut rec = sample_room_record(1, "");
        let id = p::bytes(1, &sk_string(&rec.username).unwrap());
        let raw =
            |mask: u64, flags: u64| [id.clone(), p::uint(7, mask), p::uint(8, flags)].concat();
        rec.raw = raw(0x800, 1);
        assert_eq!(is_group_saved_to_contacts(&rec), None);
        rec.raw = raw(1, 1);
        assert_eq!(is_group_saved_to_contacts(&rec), Some(true));
        rec.raw
            .extend(p::bytes(89, &p::bytes(2, &p::bytes(4, &p::uint(1, 8)))));
        assert_eq!(is_group_saved_to_contacts(&rec), None);
        rec.raw = raw(1, u64::MAX);
        assert_eq!(is_group_saved_to_contacts(&rec), None);
        rec.raw = raw(1, 0);
        rec.username = "another@chatroom".into();
        assert_eq!(is_group_saved_to_contacts(&rec), None);
    }

    #[test]
    fn toggles_saved_to_contacts_bit_and_updates_remark() {
        let rec = sample_room_record(0x2, "旧备注");
        assert_eq!(is_group_saved_to_contacts(&rec), Some(false));

        let saved_req = protocol::group_contact_request(
            &rec,
            &GroupMutation::SaveToContacts {
                group_id: rec.username.clone(),
                saved: true,
            },
        )
        .unwrap()
        .body;
        let top = p::decode(&saved_req).unwrap();
        let list = p::decode(p::data(&top, 1).unwrap()).unwrap();
        let item = p::decode(p::data(&list, 2).unwrap()).unwrap();
        assert_eq!(p::scalar(&item, 1).unwrap(), 2);
        let mod_raw =
            p::decode(p::data(&p::decode(p::data(&item, 2).unwrap()).unwrap(), 2).unwrap())
                .unwrap();
        assert_eq!(p::scalar(&mod_raw, 8).unwrap(), 0x3);

        let remark_req = protocol::group_contact_request(
            &rec,
            &GroupMutation::Remark {
                group_id: rec.username.clone(),
                remark: "新备注".into(),
            },
        )
        .unwrap()
        .body;
        let r_top = p::decode(&remark_req).unwrap();
        let r_list = p::decode(p::data(&r_top, 1).unwrap()).unwrap();
        let r_item = p::decode(p::data(&r_list, 2).unwrap()).unwrap();
        let r_mod =
            p::decode(p::data(&p::decode(p::data(&r_item, 2).unwrap()).unwrap(), 2).unwrap())
                .unwrap();
        let sk_remark = p::decode(p::data(&r_mod, 10).unwrap()).unwrap();
        assert_eq!(
            std::str::from_utf8(p::data(&sk_remark, 1).unwrap()).unwrap(),
            "新备注"
        );
    }
}
