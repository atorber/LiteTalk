use crate::*;
use wechat_protocol::{protobuf as p, wire, AccountState, AuthSnapshot, DeviceProfile};

pub(crate) fn fixture_state() -> AccountState {
    AccountState {
        schema: 1,
        device: DeviceProfile {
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
        auth_snapshot: AuthSnapshot::default(),
        long_host: "long.weixin.qq.com".into(),
        short_host: "szshort.weixin.qq.com".into(),
    }
}

fn sns_key(pairs: &[(u64, u64)]) -> Vec<u8> {
    let mut fields = vec![p::uint(1, pairs.len() as u64)];
    fields.extend(pairs.iter().map(|&(key, value)| {
        p::bytes(
            2,
            &p::message(&[p::uint(1, key), p::uint(2, value)]).unwrap(),
        )
    }));
    p::message(&fields).unwrap()
}

#[test]
fn moments_sync_builder_distinguishes_bootstrap_sentinel_and_owned_cursor() {
    let state = fixture_state();
    for (key, expected) in [
        (vec![], vec![0]),
        (sns_key(&[(7, 11)]), sns_key(&[(7, 11)])),
    ] {
        let request = moments_sync_request(&state, &key).unwrap();
        assert_eq!(
            request,
            wechat_protocol::moments::sync_request(&state, &key).unwrap()
        );
        let fields = p::decode(&request).unwrap();
        assert_eq!(p::scalar(&fields, 2).unwrap(), 0x100);
        assert_eq!(p::unbuffer(p::data(&fields, 3).unwrap()).unwrap(), expected);
        assert_eq!(
            p::data(&fields, 1).unwrap(),
            wire::base_request(&state.device, state.uin, 0).unwrap()
        );
    }
    assert!(moments_sync_request(&state, &vec![0; 65537]).is_err());
}

#[test]
fn moments_sync_attempts_are_unique_and_preserve_the_cursor_and_cached_mode() {
    use MomentsSyncWireMode::*;
    let state = fixture_state();
    for (key, count) in [(vec![], 4), (sns_key(&[(5, 9)]), 2)] {
        let modes: Vec<_> = MomentsSyncWireMode::attempts(&key, None).collect();
        assert_eq!(modes.len(), count);
        assert_eq!(modes[0], StandardEmptyKey);
        let mut requests = std::collections::HashSet::new();
        for mode in modes {
            let request = moments_sync_request_with_mode(&state, &key, mode).unwrap();
            if !key.is_empty() {
                let fields = p::decode(&request).unwrap();
                let field = if mode == StandardEmptyKey { 3 } else { 2 };
                assert_eq!(p::unbuffer(p::data(&fields, field).unwrap()).unwrap(), key);
            }
            assert!(requests.insert(request));
        }
        for mode in [
            StandardEmptyKey,
            StandardCountZeroKey,
            SwappedEmptyKey,
            SwappedCountZeroKey,
        ] {
            assert_eq!(
                MomentsSyncWireMode::attempts(&key, Some(mode)).collect::<Vec<_>>(),
                [mode]
            );
        }
    }
}

#[test]
fn moments_sync_key_merge_keeps_untouched_pairs_unsigned_max_and_order() {
    let old = sns_key(&[(9, u32::MAX.into()), (1, 8)]);
    let delta = sns_key(&[(9, 2), (4, 12), (1, 10)]);
    assert_eq!(
        merge_moments_sync_key(&old, &delta).unwrap(),
        sns_key(&[(1, 10), (4, 12), (9, u32::MAX.into())])
    );
    assert_eq!(merge_moments_sync_key(&old, &[]).unwrap(), old);
    assert_eq!(merge_moments_sync_key(&[], &delta).unwrap(), delta);
    assert!(merge_moments_sync_key(&[], &[]).unwrap().is_empty());
    let nested = [p::uint(1, 7), p::uint(2, 8), p::uint(3, 9)].concat();
    for key in [
        [p::uint(1, 1), p::bytes(2, &nested)].concat(),
        [p::uint(1, 1), p::bytes(3, &nested)].concat(),
        sns_key(&[(7, 1), (7, 2)]),
        sns_key(&[(1, u64::MAX)]),
    ] {
        assert!(merge_moments_sync_key(&[], &key).is_err());
        assert!(merge_moments_sync_key(&key, &[]).is_err());
    }
}

#[test]
fn moments_sync_preserves_wide_ids_and_refuses_lossy_cursor_merges() {
    let action = p::message(&[
        p::bytes(1, b"fixture"),
        p::uint(5, 2),
        p::uint(12, u64::MAX),
        p::uint(13, 4294967297),
    ])
    .unwrap();
    let cmd = MomentsSyncCommand {
        id: 46,
        payload: p::message(&[p::uint(1, 42), p::bytes(3, &action)]).unwrap(),
        raw: vec![],
    };
    let group = cmd.action_group().unwrap().unwrap();
    assert_eq!(group.action.comment_id, None);
    assert_eq!(group.action.comment_id2, Some(4294967297));
    assert_eq!(group.action.reply_comment_id2, Some(u64::MAX));
    let key = sns_key(&[(1, 2)]);
    let extra = [key.clone(), p::uint(3, 1)].concat();
    let mut wrong = key.clone();
    wrong[1] = 2;
    for bad in [wrong, extra, sns_key(&[(1, 2), (1, 3)])] {
        assert!(merge_moments_sync_key(&key, &bad).is_err());
        assert!(merge_moments_sync_key(&bad, &[]).is_err());
    }
    let full = sns_key(&(0..256).map(|k| (k, 1)).collect::<Vec<_>>());
    assert!(merge_moments_sync_key(&full, &sns_key(&[(256, 1)])).is_err());
}

#[test]
fn moments_sync_rejects_malformed_cursor_and_command_wrappers() {
    let payload = p::uint(1, 7);
    let good = p::buffer(&payload);
    let bad = p::message(&[p::uint(1, 6), p::bytes(2, &payload)]).unwrap();
    let page = |command: &[u8], cursor: &[u8]| {
        let item = p::message(&[p::uint(1, 45), p::bytes(2, command)]).unwrap();
        let list = p::message(&[p::uint(1, 1), p::bytes(2, &item)]).unwrap();
        p::message(&[
            p::bytes(1, &p::uint(1, 0)),
            p::bytes(2, &list),
            p::bytes(4, cursor),
        ])
        .unwrap()
    };
    let key = p::buffer(&[8, 0]);
    assert_eq!(
        decode_moments_sync(&page(&good, &key), &[])
            .unwrap()
            .commands
            .len(),
        1
    );
    assert!(decode_moments_sync(&page(&bad, &key), &[]).is_err());
    assert!(decode_moments_sync(&page(&good, &bad), &[]).is_err());
}

#[tokio::test]
async fn moments_standard_upload_shares_pinned_route_and_never_retries_in_plaintext() {
    use std::{
        sync::atomic::{AtomicUsize, Ordering},
        time::Duration,
    };
    use wechat_protocol::{
        moments as up,
        transport::{AsyncByteStream, StreamTransport, TransportError, TransportFuture},
    };
    struct Closed(AtomicUsize);
    impl StreamTransport for Closed {
        fn connect<'a>(
            &'a self,
            _: &'a str,
            _: u16,
            _: Duration,
        ) -> TransportFuture<'a, anyhow::Result<Box<dyn AsyncByteStream>>> {
            panic!("standard upload must not use the plaintext transport")
        }
        fn connect_tls<'a>(
            &'a self,
            host: &'a str,
            port: u16,
            sni: &'a str,
            _: Duration,
        ) -> TransportFuture<'a, anyhow::Result<Box<dyn AsyncByteStream>>> {
            assert_eq!((host, port, sni), ("1.1.1.1", 443, "sni.wxapp.tc.qq.com"));
            self.0.fetch_add(1, Ordering::Relaxed);
            Box::pin(async { Err(TransportError::TlsUnsupported.into()) })
        }
    }
    let account = fixture_state();
    let group = [
        p::uint(1, 1),
        p::uint(2, account.uin.into()),
        p::bytes(6, &p::bytes(1, b"8.8.8.8")),
        p::bytes(8, &p::buffer(b"fixture")),
    ]
    .concat();
    let rule = [
        p::uint(1, 1),
        p::uint(2, 3),
        p::uint(3, 0),
        p::uint(4, 0),
        p::uint(5, 1),
        p::uint(6, 1),
    ]
    .concat();
    let config = [
        p::uint(1, 1),
        p::uint(2, 5),
        p::uint(3, 0x01010101),
        p::uint(7, 443),
        p::bytes(8, b"fixture"),
        p::uint(21, 1),
    ]
    .concat();
    let table = [
        p::uint(1, 1),
        p::uint(2, account.uin.into()),
        p::uint(3, 1),
        p::uint(4, 1),
        p::uint(5, 1),
        p::bytes(7, &config),
        p::bytes(8, &rule),
    ]
    .concat();
    let reply = [
        p::bytes(1, &p::uint(1, 0)),
        p::bytes(2, &group),
        p::bytes(5, &p::buffer(&table)),
    ]
    .concat();
    let routes = up::decode_sns_cdn_routes(&reply, &account).unwrap();
    let closed = Closed(AtomicUsize::new(0));
    for (kind, selector, cover) in [
        (
            up::SnsUploadKind::Photo,
            SnsNormalCdnRoute::ordinary_image_upload(
                up::SNS_PHOTO_APP_TYPE,
                up::SNS_PHOTO_FILE_TYPE,
            ),
            None,
        ),
        (
            up::SnsUploadKind::Video,
            SnsNormalCdnRoute::ordinary_video_upload(
                up::SNS_VIDEO_APP_TYPE,
                up::SNS_VIDEO_FILE_TYPE,
            ),
            Some(vec![3; 16]),
        ),
    ] {
        let pin = decode_sns_normal_cdn_config(&reply, &account, selector).unwrap();
        assert_eq!(pin.server_ips, [std::net::Ipv4Addr::new(1, 1, 1, 1)]);
        let asset = up::SnsUpload {
            kind,
            data: vec![1; 32],
            cover,
            width: 1,
            height: 1,
            file_key: "fixture".into(),
        };
        assert!(
            up::upload_sns(&routes, &asset, &closed, Duration::from_secs(1))
                .await
                .is_err()
        );
    }
    assert_eq!(closed.0.load(Ordering::Relaxed), 2);
}

#[test]
fn decode_sns_download_cdn_config_handles_negative_seq_packed_ports_and_group_fallbacks() {
    let account = fixture_state();
    let group_with_ip = |ip: &str| {
        [
            p::uint(1, 1),
            p::uint(2, account.uin.into()),
            p::bytes(6, &p::bytes(1, ip.as_bytes())),
            p::bytes(8, &p::buffer(b"key")),
        ]
        .concat()
    };
    let normal_group = group_with_ip("1.1.1.1");
    let app_group = group_with_ip("8.8.8.8");
    let sns_group = group_with_ip("9.9.9.9");

    // 1. Negative sequence (-1 sign-extended) and packed ports [443, 80] in field 5.
    let rule_neg = [
        p::uint(1, (-1i32) as i64 as u64),
        p::uint(2, 3),
        p::uint(3, 150),
        p::uint(4, 20205),
        p::uint(5, 2),
        p::uint(6, 7),
    ]
    .concat();
    let packed_ports = vec![0xbb, 0x03, 0x50]; // varints 443, 80
    let config = [
        p::uint(1, 7),
        p::uint(2, 2),
        p::uint(3, u32::from_le_bytes([4, 4, 4, 4]).into()),
        p::bytes(7, &packed_ports),
        p::bytes(8, b"auth"),
    ]
    .concat();
    let table = [
        p::uint(1, 1),
        p::uint(2, account.uin.into()),
        p::bytes(7, &config),
        p::bytes(8, &rule_neg),
    ]
    .concat();
    let reply_rule = [
        p::bytes(1, &p::uint(1, 0)),
        p::bytes(2, &normal_group),
        p::bytes(5, &p::buffer(&table)),
    ]
    .concat();
    let thumb_route = SnsNormalCdnRoute {
        app_protocol: 3,
        scene: 150,
        file_type: 20205,
        operation: 2,
    };
    let pin = decode_sns_download_cdn_config(&reply_rule, &account, thumb_route).unwrap();
    assert_eq!(pin.server_ips, [std::net::Ipv4Addr::new(4, 4, 4, 4)]);

    // 2. Field 5 has no matching rule -> falls back to AppDnsInfo (field 4).
    let other_route = SnsNormalCdnRoute {
        app_protocol: 3,
        scene: 102,
        file_type: 20202,
        operation: 2,
    };
    let reply_app_fallback = [
        p::bytes(1, &p::uint(1, 0)),
        p::bytes(2, &normal_group),
        p::bytes(3, &sns_group),
        p::bytes(4, &app_group),
        p::bytes(5, &p::buffer(&table)),
    ]
    .concat();
    let pin_app =
        decode_sns_download_cdn_config(&reply_app_fallback, &account, other_route).unwrap();
    assert_eq!(pin_app.server_ips, [std::net::Ipv4Addr::new(8, 8, 8, 8)]);

    // 3. Field 5 absent and field 4 unusable/absent -> falls back to SnsDnsInfo (field 3).
    let reply_sns_fallback = [
        p::bytes(1, &p::uint(1, 0)),
        p::bytes(2, &normal_group),
        p::bytes(3, &sns_group),
    ]
    .concat();
    let pin_sns =
        decode_sns_download_cdn_config(&reply_sns_fallback, &account, thumb_route).unwrap();
    assert_eq!(pin_sns.server_ips, [std::net::Ipv4Addr::new(9, 9, 9, 9)]);
}
