//! Strict offline decoding of a supported subset of call system messages.
//!
//! This does not admit an invitation or deliver it to a controller. The caller
//! must separately verify account/recipient identity, fresh receipt admission,
//! current room/attempt and notification ordering. Even successful decoding does
//! not complete an official profile projection or advance its cursor. Retain
//! the original message for unknown effects, whether this returns None or Err.

pub use wechat_protocol::calls::system_message::{
    decode_system_control, DecodedCallControl, NotificationFamily,
};

#[cfg(test)]
mod tests {
    use super::*;
    use base64::{engine::general_purpose::STANDARD, Engine};
    use wechat_protocol::{protobuf as p, wire::AddMessage};

    fn message(kind: i32, xml: &str) -> AddMessage {
        AddMessage {
            from: "synthetic-peer".into(),
            to: "synthetic-self".into(),
            peer: "synthetic-peer".into(),
            sender_id: None,
            outgoing: false,
            server_message_id: Some("123".into()),
            numbered1: 0,
            message_type: kind,
            content: xml.as_bytes().to_vec(),
            content_text: None,
            numbered6: 0,
            numbered7: 0,
            inline_data: vec![],
            created_at: 100,
            msgsource: None,
            opaque11: None,
            numbered13: None,
            server_sequence: None,
            raw: vec![],
        }
    }

    fn carrier(invite: bool) -> Vec<u8> {
        let inner = p::message(&[p::uint(1, 42), p::uint(2, 43), p::uint(3, 7), p::uint(4, 2)])
            .unwrap();
        let third = p::message(&[p::uint(1, if invite { 2 } else { 3 }), p::bytes(2, &inner)]).unwrap();
        p::message(&[p::bytes(if invite { 6 } else { 2 }, &third)]).unwrap()
    }

    #[test]
    fn reexport_decodes_ilinkvoip_and_mobile_voipmt_and_fails_closed_on_dtd() {
        let ilink = format!(
            "<sysmsg type='ilinkvoip'><voipmt><invite>{}</invite></voipmt></sysmsg>",
            STANDARD.encode(carrier(true))
        );
        let decoded = decode_system_control(&message(10002, &ilink))
            .unwrap()
            .unwrap();
        assert_eq!(decoded.family, NotificationFamily::ILinkVoip);

        let mut mt_msg = message(
            10002,
            &format!(
                "<sysmsg type='voipmt'><multitalk_mode>1</multitalk_mode><voipmt><invite>{}</invite><tipsbar>1</tipsbar></voipmt></sysmsg>",
                STANDARD.encode(carrier(true))
            ),
        );
        mt_msg.from = "room@chatroom".into();
        let mt = decode_system_control(&mt_msg).unwrap().unwrap();
        assert_eq!(mt.family, NotificationFamily::VoipMt);
        assert_eq!(mt.source_sender, None);

        let dtd = format!("<!DOCTYPE sysmsg [<!ENTITY x SYSTEM 'file:///private'>]>{ilink}");
        assert!(decode_system_control(&message(10002, &dtd)).is_err());
    }
}
