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
    use wechat_protocol::protobuf as p;
    use wechat_protocol::{
        calls::{incoming::NotificationPayload, signaling::MAX_SIGNALING_BYTES},
        wire::AddMessage,
    };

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
        let inner = p::message(&[
            p::uint(1, 42),
            p::uint(2, 43),
            p::uint(3, 7),
            p::uint(4, 2),
            p::uint(99, 1),
        ])
        .unwrap();
        let third = p::message(&[
            p::uint(1, if invite { 2 } else { 3 }),
            p::bytes(2, &inner),
            p::bytes(90, b"future"),
        ])
        .unwrap();
        p::message(&[p::bytes(if invite { 6 } else { 2 }, &third), p::uint(88, 9)]).unwrap()
    }

    fn xml(family: &str, child: &str, raw: &[u8]) -> String {
        format!(
            "<sysmsg type='{family}'><voipmt><{child}>{}</{child}></voipmt></sysmsg>",
            STANDARD.encode(raw)
        )
    }

    #[test]
    fn group_transport_prefix_is_separate_from_the_preserved_control() {
        let source = format!("test-sender:\n{}", xml("voipmt", "invite", &carrier(true)));
        let mut input = message(10002, &source);
        input.from = "test@chatroom".into();
        let control = decode_system_control(&input).unwrap().unwrap();
        assert_eq!(control.source_sender.as_deref(), Some("test-sender"));
        assert_eq!(p::scalar(control.carrier.fields(), 88).unwrap(), 9);
        assert_eq!(input.content, source.as_bytes());
        // A sender prefix is recognized only in a group message envelope.
        input.from = "test-direct".into();
        assert!(decode_system_control(&input).is_err());
    }

    #[test]
    fn invalid_group_transport_prefixes_do_not_decode_as_calls() {
        for prefix in ["", "bad:sender", "room@chatroom", "bad\nsender"] {
            let source = format!("{prefix}:\n{}", xml("voipmt", "invite", &carrier(true)));
            let mut input = message(10002, &source);
            input.from = "test@chatroom".into();
            assert!(decode_system_control(&input).is_err());
        }
        let mut input = message(10002, &xml("voipmt", "invite", &carrier(true)));
        input.from = "test@chatroom".into();
        assert!(decode_system_control(&input).is_err());
    }

    #[test]
    fn invitation_uses_root_family_and_preserves_all_wire_layers() {
        for (name, family) in [
            ("ilinkvoip", NotificationFamily::ILinkVoip),
            ("voipmt", NotificationFamily::VoipMt),
        ] {
            let source = xml(name, "invite", &carrier(true));
            let input = message(10002, &source);
            let control = decode_system_control(&input).unwrap().unwrap();
            assert_eq!(control.family, family);
            assert_eq!(p::scalar(control.carrier.fields(), 88).unwrap(), 9);
            assert_eq!(
                p::data(&control.conference.unknown_fields, 90).unwrap(),
                b"future"
            );
            let NotificationPayload::Invite(invite) = control.payload else {
                panic!("wrong control")
            };
            assert_eq!(invite.room_id, Some(42));
            assert_eq!(invite.room_type, Some(2));
            assert_eq!(p::scalar(&invite.unknown_fields, 99).unwrap(), 1);
            assert_eq!(input.content, source.as_bytes());
            assert!(input.server_sequence.is_none());
        }

        for (family, child) in [("ilinkvoip", "cancel"), ("voipmt", "cancelinvite")] {
            let control =
                decode_system_control(&message(10002, &xml(family, child, &carrier(false))))
                    .unwrap()
                    .unwrap();
            let NotificationPayload::Cancel(cancel) = control.payload else {
                panic!("wrong control")
            };
            assert_eq!(cancel.room_key, Some(43));
            assert_eq!(cancel.reason, Some(2));
        }
        for (family, child) in [
            ("voipmt", "cancel"),
            ("ilinkvoip", "cancelinvite"),
            ("voipmt", "banner"),
            ("ilinkvoip", "tipsbar"),
        ] {
            assert!(
                decode_system_control(&message(10002, &xml(family, child, &carrier(false))))
                    .is_err()
            );
        }

        let encoded = STANDARD.encode(carrier(true));
        let cdata = format!("<sysmsg type='ilinkvoip'><voipmt><invite><![CDATA[{encoded}]]></invite></voipmt></sysmsg>");
        assert!(decode_system_control(&message(10002, &cdata))
            .unwrap()
            .is_some());
    }

    #[test]
    fn malformed_ambiguous_extended_and_oversized_xml_fail_closed() {
        let valid = xml("ilinkvoip", "invite", &carrier(true));
        let invalid = [
            format!("<!DOCTYPE sysmsg [<!ENTITY x SYSTEM 'file:///private'>]>{valid}"),
            valid.replace("<sysmsg ", "<sysmsg xmlns='urn:unknown' "),
            valid.replace("<sysmsg ", "<sysmsg extra='1' "),
            valid.replace("<voipmt>", "<voipmt type='ilinkvoip'>"),
            valid.replace("</voipmt>", "<tipsbar>opaque</tipsbar></voipmt>"),
            valid.replace("</invite>", "<unknown/></invite>"),
            valid.replace("</sysmsg>", "</sysmsg><sysmsg/>"),
            valid.replace("<invite>", "<invite><!--comment-->"),
            valid.replace("<invite>", "<invite><?unknown value?>"),
        ];
        for source in invalid {
            assert!(decode_system_control(&message(10002, &source)).is_err());
        }
        assert!(
            decode_system_control(&message(10002, &"x".repeat(MAX_SIGNALING_BYTES + 1))).is_err()
        );
        let many = format!(
            "<sysmsg type='ilinkvoip'><voipmt>{}</voipmt></sysmsg>",
            "<invite/>".repeat(129)
        );
        assert!(decode_system_control(&message(10002, &many)).is_err());

        let valid = xml("ilinkvoip", "invite", &carrier(true));
        assert!(decode_system_control(&message(50, &valid))
            .unwrap()
            .is_none());
        assert!(
            decode_system_control(&message(10002, &valid.replace("ilinkvoip", "unhandled")))
                .unwrap()
                .is_none()
        );
        assert!(
            decode_system_control(&message(10002, "<msg type='ilinkvoip'/>"))
                .unwrap()
                .is_none()
        );
        assert!(decode_system_control(&message(
            10002,
            &valid.replace("sysmsg type='ilinkvoip'", "sysmsg")
        ))
        .unwrap()
        .is_none());
        assert!(decode_system_control(&message(
            10002,
            &xml("ilinkvoip", "invite", &carrier(false))
        ))
        .is_err());

        for encoded in ["__8=", "Zg", "Zg===", " Zg==", "Zg==\n", "Zh==", ""] {
            let source = format!(
                "<sysmsg type='ilinkvoip'><voipmt><invite>{encoded}</invite></voipmt></sysmsg>"
            );
            assert!(decode_system_control(&message(10002, &source)).is_err());
        }
    }
}
