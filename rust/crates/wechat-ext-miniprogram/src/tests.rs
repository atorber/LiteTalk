use super::*;
use aes::cipher::{block_padding::NoPadding, BlockEncryptMut, KeyIvInit};
use wechat_protocol::{protobuf as p, AccountState};

type Aes256CbcEnc = cbc::Encryptor<aes::Aes256>;

#[test]
fn pbkdf2_hmac_sha1_matches_rfc6070_vector() {
    let mut out = [0u8; 20];
    crypto::pbkdf2_hmac_sha1(b"password", b"salt", 1, &mut out).unwrap();
    assert_eq!(hex::encode(out), "0c60c80f961f0e71f3a9b524af6012062fe037a6");
}

#[test]
fn wxapkg_multiblock_derivation_and_digest_consistency() {
    let mut out = [0u8; 32];
    crypto::pbkdf2_hmac_sha1(b"fixture", b"legacy-format", 1000, &mut out).unwrap();
    assert_eq!(
        hex::encode(out),
        "9204ffd144a22e8e22ce4d6c5a2b215b9fc9db57405c69414d88ff2447f8af71"
    );
    assert!(crypto::pbkdf2_hmac_sha1(b"fixture", b"salt", 0, &mut out).is_err());
    let id = Some("900150983CD24FB0D6963F7D28E17F72");
    assert!(crypto::package_digest_matches(b"abc", id));
    assert!(!crypto::package_digest_matches(b"abcd", id));
    assert!(!crypto::package_digest_matches(b"abc", Some("bad")));
    assert!(crypto::package_digest_matches(b"abc", None));
}

#[test]
fn wxapkg_build_encrypt_v1mmwx_and_unpack_roundtrip() {
    let app_id = "wx1234567890abcdef";
    let demo_plain = demo_pkg::build_demo_wxapkg_bytes().expect("demo build");
    assert_eq!(demo_plain[0], 0xBE);

    // Encrypt using V1MMWX scheme (AES-256-CBC on first 1024 bytes + XOR tail)
    assert!(demo_plain.len() > 1024);
    let mut key = [0u8; 32];
    crypto::pbkdf2_hmac_sha1(app_id.as_bytes(), b"saltiest", 1000, &mut key).unwrap();
    let mut head_buf = demo_plain[..1024].to_vec();
    let enc = Aes256CbcEnc::new_from_slices(&key, b"the iv: 16 bytes").unwrap();
    let enc_head = enc
        .encrypt_padded_mut::<NoPadding>(&mut head_buf, 1024)
        .unwrap();

    let xor_key = app_id.as_bytes()[app_id.len() - 2];
    let mut v1mmwx = Vec::from(*b"V1MMWX");
    v1mmwx.extend_from_slice(&enc_head[..1024]);
    v1mmwx.extend(demo_plain[1024..].iter().map(|b| b ^ xor_key));

    let pkg = MiniProgramPackage::from_raw_wxapkg(&v1mmwx, app_id).expect("decrypt & unpack");
    assert_eq!(pkg.config.normalized_entry_page(), "pages/index/index");
    assert!(pkg.get_file("/app-wxss.js").is_some());
    assert!(pkg.get_file("/app-service.js").is_some());
}

#[test]
fn wxapkg_accepts_package_larger_than_legacy_64_mib_cap() {
    let config = br#"{"entryPagePath":"pages/index/index","pages":["pages/index/index"]}"#;
    let payload = vec![0u8; 64 * 1024 * 1024 + 1];
    let raw = MiniProgramPackage::build_plain_wxapkg(&[
        ("/app-config.json", config),
        ("/app-service.js", &payload),
    ])
    .expect("build large package");
    assert!(raw.len() > 64 * 1024 * 1024);

    let pkg = MiniProgramPackage::from_plain_wxapkg(&raw, "wx_large_package")
        .expect("a package larger than 64 MiB must unpack");
    assert_eq!(pkg.config.normalized_entry_page(), "pages/index/index");
    assert_eq!(
        pkg.get_file("/app-service.js").map(|b| b.len()),
        Some(payload.len())
    );
}

#[test]
fn launch_context_parses_chat_and_moments_xml() {
    let chat_xml = r#"<msg><appmsg><type>33</type><title>点餐助手</title><des>快速下单</des><sourcedisplayname>示例门店</sourcedisplayname><weappinfo><appid>wxabcdef1234567890</appid><username>gh_sample@app</username><pagepath>pages/menu/index.html?store=99&amp;tag=vip</pagepath><version>12</version><type>0</type><shareId>share_tok_1</shareId></weappinfo></appmsg></msg>"#;
    let doc = roxmltree::Document::parse(chat_xml).unwrap();
    let app = doc
        .root_element()
        .children()
        .find(|n| n.tag_name().name() == "appmsg")
        .unwrap();
    let ctx = MiniProgramLaunchContext::from_chat_appmsg(
        app,
        Some("12345@chatroom"),
        true,
        Some("wxid_self"),
    )
    .expect("chat launch");
    assert_eq!(ctx.app_id, "wxabcdef1234567890");
    assert_eq!(ctx.username.as_deref(), Some("gh_sample@app"));
    assert_eq!(ctx.scene, scene::GROUP_CARD_WITH_SHARE_TICKET);
    assert_eq!(ctx.share_ticket.as_deref(), Some("share_tok_1"));
    assert_eq!(ctx.query.get("store").map(String::as_str), Some("99"));
    assert_eq!(ctx.query.get("tag").map(String::as_str), Some("vip"));
    assert_eq!(ctx.version_type, 0);
    let (route, _) = ctx.resolved_route_and_query("pages/index/index");
    assert_eq!(route, "pages/menu/index");

    // Stale/missing route falls back to AppConfig.normalized_entry_page() while keeping query params.
    let cfg = crate::wxapkg::AppConfig {
        entry_page_path: Some("pages/home/index.html".into()),
        pages: vec!["pages/home/index".into()],
        ..Default::default()
    };
    let stale_ctx = MiniProgramLaunchContext {
        app_id: "wxc026e7662ec26a3a".into(),
        page_path: Some("pages/index/index?word=AI".into()),
        ..Default::default()
    };
    let (resolved, q) = stale_ctx.resolved_route_and_query_for_config(&cfg);
    assert_eq!(resolved, "pages/home/index");
    assert_eq!(q.get("word").map(String::as_str), Some("AI"));

    let valid_ctx = MiniProgramLaunchContext {
        app_id: "wxc026e7662ec26a3a".into(),
        page_path: Some("pages/home/index?word=AI".into()),
        ..Default::default()
    };
    let (valid_resolved, valid_q) = valid_ctx.resolved_route_and_query_for_config(&cfg);
    assert_eq!(valid_resolved, "pages/home/index");
    assert_eq!(valid_q.get("word").map(String::as_str), Some("AI"));

    // Stub empty AppConfig preserves any requested route.
    let stub_cfg = crate::wxapkg::AppConfig::default();
    let (stub_resolved, _) = stale_ctx.resolved_route_and_query_for_config(&stub_cfg);
    assert_eq!(stub_resolved, "pages/index/index");

    // Formal share cards carry `<weappinfo><type>2</type>` without `<pkginfo>` -> must resolve to release (0)
    let formal_card_xml = r#"<msg><appmsg><type>33</type><title>瑞幸咖啡</title><weappinfo><appid>wx21c7506e98a2fe75</appid><username>gh_fa66ea1664f1@app</username><pagepath>pages/index/home.html</pagepath><version>967</version><type>2</type></weappinfo></appmsg></msg>"#;
    let fdoc = roxmltree::Document::parse(formal_card_xml).unwrap();
    let fapp = fdoc
        .root_element()
        .children()
        .find(|n| n.tag_name().name() == "appmsg")
        .unwrap();
    let fctx = MiniProgramLaunchContext::from_chat_appmsg(fapp, None, false, None).unwrap();
    assert_eq!(fctx.version_type, 0);
    assert_eq!(fctx.version, Some(967));

    // Explicit trial `<pkginfo><type>2</type>` or `<versiontype>1</versiontype>` must be honored
    let trial_xml = r#"<msg><appmsg><type>33</type><title>体验版</title><weappinfo><appid>wx1111222233334444</appid><type>2</type><pkginfo><type>2</type></pkginfo></weappinfo></appmsg></msg>"#;
    let tdoc = roxmltree::Document::parse(trial_xml).unwrap();
    let tapp = tdoc
        .root_element()
        .children()
        .find(|n| n.tag_name().name() == "appmsg")
        .unwrap();
    let tctx = MiniProgramLaunchContext::from_chat_appmsg(tapp, None, false, None).unwrap();
    assert_eq!(tctx.version_type, 2);

    let dev_xml = r#"<msg><appmsg><type>33</type><title>开发版</title><weappinfo><appid>wx1111222233334444</appid><type>2</type><versiontype>1</versiontype></weappinfo></appmsg></msg>"#;
    let ddoc = roxmltree::Document::parse(dev_xml).unwrap();
    let dapp = ddoc
        .root_element()
        .children()
        .find(|n| n.tag_name().name() == "appmsg")
        .unwrap();
    let dctx = MiniProgramLaunchContext::from_chat_appmsg(dapp, None, false, None).unwrap();
    assert_eq!(dctx.version_type, 1);

    let moments_xml = r#"<TimelineObject><ContentObject><title>朋友圈分享卡片</title><description>副标题</description><contentUrl>https://example.invalid/mp</contentUrl></ContentObject><weappInfo><appUserName>gh_moment@app</appUserName><pagePath>pages/feed/item?id=7</pagePath><version>5</version></weappInfo></TimelineObject>"#;
    let mdoc = roxmltree::Document::parse(moments_xml).unwrap();
    let mctx =
        MiniProgramLaunchContext::from_moments_timeline(mdoc.root_element(), Some("wxid_self"))
            .expect("moments launch");
    assert_eq!(mctx.username.as_deref(), Some("gh_moment@app"));
    assert_eq!(mctx.scene, scene::MOMENTS_CARD);
    assert_eq!(mctx.version, Some(5));
    assert_eq!(mctx.query.get("id").map(String::as_str), Some("7"));
}

#[test]
fn protobuf_encoders_and_decoders_roundtrip() {
    let account = AccountState {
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
    };
    let attr_req =
        protocol::encode_wxa_attr_sync_request(&account, Some("gh_test@app"), None, 1007).unwrap();
    let fields: Vec<u32> = p::decode(&attr_req)
        .unwrap()
        .into_iter()
        .map(|f| f.number)
        .collect();
    assert_eq!(fields, vec![1, 2, 3, 7]);

    // Build synthetic WxaAttrSyncResponse
    let base_resp = p::message(&[p::uint(1, 0)]).unwrap();
    let kv1 = p::message(&[p::bytes(1, b"AppID"), p::bytes(2, b"wx9999888877776666")]).unwrap();
    let kv2 = p::message(&[
        p::bytes(1, b"WxaAppVersionInfo"),
        p::bytes(
            2,
            br#"{"AppVersion":42,"VersionMD5":"abc123","UseModule":true,"widget_list":[{"package_type":12,"wxapkg_md5":"m12"}],"module_list":[{"name":"__APP__","md5":"x","widget_list":[{"package_type":14,"wxapkg_md5":"m14"}]}]}"#,
        ),
    ])
    .unwrap();
    let attr_resp = p::message(&[
        p::bytes(1, &base_resp),
        p::bytes(3, &kv1),
        p::bytes(3, &kv2),
    ])
    .unwrap();
    let meta = protocol::decode_wxa_attr_sync_response(&attr_resp).unwrap();
    assert_eq!(meta.app_id, "wx9999888877776666");
    assert_eq!(meta.app_version, 42);
    assert_eq!(meta.version_md5, "abc123");
    assert!(meta.use_module);
    assert_eq!(meta.widgets.len(), 1);
    assert_eq!(meta.widgets[0].package_type, 12);
    assert_eq!(meta.modules[0].widgets[0].package_type, 14);

    // Synthetic BatchGetDownloadUrlResponse
    let item = p::message(&[
        p::uint(1, 0),
        p::bytes(2, b"https://res.wx.qq.com/pkg.wxapkg"),
        p::bytes(3, b"deadbeef"),
        p::uint(4, 123456),
        p::uint(5, 42),
    ])
    .unwrap();
    let dl_resp = p::message(&[p::bytes(1, &base_resp), p::bytes(2, &item)]).unwrap();
    let urls = protocol::decode_batch_get_download_url_response(&dl_resp).unwrap();
    assert_eq!(urls.len(), 1);
    assert_eq!(urls[0].url, "https://res.wx.qq.com/pkg.wxapkg");
    assert_eq!(urls[0].app_version, 42);
}

#[test]
fn download_response_version_uses_only_target_field_and_rejects_ambiguity() {
    let decode = |fields: &[Vec<u8>]| {
        let base = p::message(&[p::uint(1, 0)]).unwrap();
        let item = p::message(fields).unwrap();
        let raw = p::message(&[p::bytes(1, &base), p::bytes(2, &item)]).unwrap();
        protocol::decode_batch_get_download_url_response(&raw)
    };
    // These literal wire tags are independent of the request encoder.
    let valid = decode(&[vec![0x20, 0x41, 0x28, 0xb7, 0x01]]).unwrap();
    assert_eq!(valid[0].app_version, 183);
    assert!(valid[0].extra_fields.is_empty());
    assert_eq!(decode(&[p::uint(4, 183)]).unwrap()[0].app_version, 0);
    assert_eq!(decode(&[p::uint(5, 67)]).unwrap()[0].app_version, 67);
    assert!(decode(&[p::uint(5, 67), p::uint(5, 68)]).is_err());
    assert!(decode(&[p::bytes(5, b"67")]).is_err());
    assert!(decode(&[p::uint(5, 1u64 << 32)]).is_err());
}

#[test]
fn virtual_host_generates_boot_html_with_launch_context() {
    let demo_bytes = demo_pkg::build_demo_wxapkg_bytes().unwrap();
    let launch = MiniProgramLaunchContext {
        app_id: "wx_demo_001".to_string(),
        title: Some("点餐测试".to_string()),
        scene: scene::SINGLE_CHAT_CARD,
        page_path: Some("pages/detail/index?id=88".to_string()),
        account_username: Some("wxid_user".to_string()),
        is_built_in_demo: true,
        ..Default::default()
    };
    let session = MiniProgramSession::from_local_bytes("s1".into(), launch, &demo_bytes).unwrap();
    let (mime, html_bytes) = session.read_asset("/__boot__.html").unwrap();
    assert!(mime.starts_with("text/html"));
    let html = String::from_utf8(html_bytes).unwrap();
    assert!(html.contains("wx_demo_001"));
    assert!(html.contains("pages/detail/index"));
    assert!(html.contains("wxid_user"));
    assert!(session.read_asset("/__runtime__.js").is_some());
    assert!(session.read_asset("/app-wxss.js").is_some());
    assert!(session.read_asset("/app-service.js").is_some());
}

#[test]
fn batch_download_request_uses_verified_field_layout() {
    let account = AccountState {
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
    };
    let specs = vec![protocol::DownloadUrlReqSpec {
        app_id: "wx1".into(),
        module_name: Some("__APP__".into()),
        app_version: 253,
        package_type: 12,
        version_type: 0,
        need_latest_version: false,
        supported_encrypt_version: None,
        username: None,
        need_zstd: false,
        include_uin: true,
        use_real_session_key: false,
    }];
    let body = protocol::encode_batch_get_download_url_requests(&account, &specs, 1007).unwrap();
    let top = p::decode(&body).unwrap();
    let item_raw = p::optional_data(&top, 2).unwrap().unwrap();
    let item = p::decode(item_raw).unwrap();
    let numbers: Vec<u32> = item.iter().map(|f| f.number).collect();
    assert_eq!(numbers, vec![1, 4, 5, 7]);
    assert!(matches!(
        p::optional(&item, 5).unwrap(),
        Some(p::Value::Varint(0))
    ));
    assert!(matches!(
        p::optional(&item, 7).unwrap(),
        Some(p::Value::Varint(1))
    ));
    assert_eq!(
        p::decode(&body)
            .unwrap()
            .iter()
            .map(|f| f.number)
            .collect::<Vec<_>>(),
        vec![1, 2]
    );
    let base = p::decode(p::optional_data(&top, 1).unwrap().unwrap()).unwrap();
    assert_eq!(p::optional_data(&base, 1).unwrap().unwrap(), b"sessionkey");
    assert_eq!(
        p::optional_data(&base, 5).unwrap().unwrap(),
        protocol::WXA_MAC_DEVICE_TYPE.as_bytes()
    );
    assert!(p::optional(&base, 4).unwrap().is_some());
    let mut variant = specs[0].clone();
    variant.username = Some("gh_x@app".into());
    variant.need_zstd = true;
    variant.include_uin = false;
    variant.use_real_session_key = true;
    let body4 =
        protocol::encode_batch_get_download_url_requests(&account, &[variant], 1007).unwrap();
    let top4 = p::decode(&body4).unwrap();
    let base4 = p::decode(p::optional_data(&top4, 1).unwrap().unwrap()).unwrap();
    assert_eq!(
        p::optional_data(&base4, 1).unwrap().unwrap(),
        account.session_key.as_slice()
    );
    let item4 = p::decode(p::optional_data(&top4, 2).unwrap().unwrap()).unwrap();
    assert_eq!(
        item4.iter().map(|f| f.number).collect::<Vec<_>>(),
        vec![1, 4, 5, 6]
    );
    let pkg4 = p::decode(p::optional_data(&item4, 1).unwrap().unwrap()).unwrap();
    assert_eq!(p::optional_data(&pkg4, 2).unwrap().unwrap(), b"gh_x@app");
    let mut enc_spec = specs[0].clone();
    enc_spec.supported_encrypt_version = Some(1);
    let body3 =
        protocol::encode_batch_get_download_url_requests(&account, &[enc_spec], 1007).unwrap();
    let top3 = p::decode(&body3).unwrap();
    let item3 = p::decode(p::optional_data(&top3, 2).unwrap().unwrap()).unwrap();
    assert_eq!(
        item3.iter().map(|f| f.number).collect::<Vec<_>>(),
        vec![1, 3, 4, 5, 7]
    );
    let mut latest_spec = specs[0].clone();
    latest_spec.need_latest_version = true;
    let body2 =
        protocol::encode_batch_get_download_url_requests(&account, &[latest_spec], 1007).unwrap();
    let top2 = p::decode(&body2).unwrap();
    let item2 = p::decode(p::optional_data(&top2, 2).unwrap().unwrap()).unwrap();
    assert!(matches!(
        p::optional(&item2, 5).unwrap(),
        Some(p::Value::Varint(1))
    ));

    let ios_profile = protocol::DownloadRequestProfile {
        client_version: Some(protocol::WXA_IOS_CLIENT_VERSION),
        device_type: Some("iPhone iOS18.0".into()),
        session_key_mode: protocol::SessionKeyMode::Account,
        outer_client_version: Some(protocol::WXA_IOS_CLIENT_VERSION as u32),
        outer_scene: Some(1007),
        request_source_scene: Some(1007),
    };
    let body5 = protocol::encode_batch_get_download_url_requests_with_profile(
        &account,
        &specs,
        &ios_profile,
    )
    .unwrap();
    let top5 = p::decode(&body5).unwrap();
    assert_eq!(
        top5.iter().map(|f| f.number).collect::<Vec<_>>(),
        vec![1, 2, 3, 4]
    );
    let src5 = p::decode(p::optional_data(&top5, 4).unwrap().unwrap()).unwrap();
    assert_eq!(
        src5.iter().map(|f| f.number).collect::<Vec<_>>(),
        vec![1, 2, 3, 4]
    );
    let base5 = p::decode(p::optional_data(&top5, 1).unwrap().unwrap()).unwrap();
    assert_eq!(
        p::optional_data(&base5, 5).unwrap().unwrap(),
        b"iPhone iOS18.0"
    );
    // Integrated package_type 12 omits module_name (field 3).
    let pkg = p::decode(p::optional_data(&item, 1).unwrap().unwrap()).unwrap();
    let pkg_numbers: Vec<u32> = pkg.iter().map(|f| f.number).collect();
    assert_eq!(pkg_numbers, vec![1, 4, 5]);

    // Non-integrated package_type 4 preserves module_name (field 3).
    let mut mod_spec = specs[0].clone();
    mod_spec.package_type = 4;
    let body_mod =
        protocol::encode_batch_get_download_url_requests(&account, &[mod_spec], 1007).unwrap();
    let top_mod = p::decode(&body_mod).unwrap();
    let item_mod = p::decode(p::optional_data(&top_mod, 2).unwrap().unwrap()).unwrap();
    let pkg_mod = p::decode(p::optional_data(&item_mod, 1).unwrap().unwrap()).unwrap();
    assert_eq!(
        pkg_mod.iter().map(|f| f.number).collect::<Vec<_>>(),
        vec![1, 3, 4, 5]
    );
    assert_eq!(p::optional_data(&pkg_mod, 3).unwrap().unwrap(), b"__APP__");
}

#[test]
fn cdn_download_url_request_and_response_roundtrip() {
    let account = AccountState {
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
    };
    let req_integrated = protocol::encode_get_wxa_cdn_download_url_request(
        &account,
        &protocol::CdnDownloadUrlReqSpec {
            app_id: "wx1".into(),
            app_version: 41,
            version_md5: Some("md5hex".into()),
            package_type: 0,
            module_name: Some("__APP__".into()),
            scene: 1007,
        },
    )
    .unwrap();
    let f_int = p::decode(&req_integrated).unwrap();
    assert_eq!(
        f_int.iter().map(|f| f.number).collect::<Vec<_>>(),
        vec![1, 2, 3, 4, 5, 6, 7, 9, 18, 19]
    );
    assert_eq!(p::optional_data(&f_int, 5).unwrap().unwrap(), b"md5hex");

    let req_mod = protocol::encode_get_wxa_cdn_download_url_request(
        &account,
        &protocol::CdnDownloadUrlReqSpec {
            app_id: "wx1".into(),
            app_version: 253,
            version_md5: None,
            package_type: 4,
            module_name: Some("__APP__".into()),
            scene: 1007,
        },
    )
    .unwrap();
    let f_mod = p::decode(&req_mod).unwrap();
    assert_eq!(
        f_mod.iter().map(|f| f.number).collect::<Vec<_>>(),
        vec![1, 2, 3, 4, 6, 7, 8, 9, 18, 19]
    );
    assert_eq!(p::optional_data(&f_mod, 8).unwrap().unwrap(), b"__APP__");

    let base_resp = p::message(&[p::uint(1, 0)]).unwrap();
    let cdn_resp = p::message(&[
        p::bytes(1, &base_resp),
        p::uint(2, 0),
        p::bytes(3, b"https://res.wx.qq.com/1139.wxapkg"),
        p::uint(4, 3600),
        p::bytes(5, b"https://res.wx.qq.com/patch.wxapkg"),
        p::bytes(8, b"https://res.wx.qq.com/zstd.wxapkg"),
    ])
    .unwrap();
    let decoded = protocol::decode_get_wxa_cdn_download_url_response(&cdn_resp).unwrap();
    assert_eq!(decoded.ret, 0);
    assert_eq!(decoded.url, "https://res.wx.qq.com/1139.wxapkg");
    assert_eq!(decoded.lifespan, 3600);
    assert_eq!(decoded.patch_url, "https://res.wx.qq.com/patch.wxapkg");
    assert_eq!(decoded.zstd_url, "https://res.wx.qq.com/zstd.wxapkg");
}

#[test]
fn main_package_fallback_keeps_all_distinct_urls_in_priority_order() {
    let item = |url: &str, package_type: u32, is_zstd: bool| DownloadUrlItem {
        url: url.to_string(),
        package_type,
        is_zstd,
        ..Default::default()
    };
    let ordered = main_package_candidates(vec![
        item("", 22, false),
        item("https://cdn/zstd", 22, true),
        item("https://cdn/other", 99, false),
        item("https://cdn/main22", 22, false),
        item("https://cdn/main4", 4, false),
        item("https://cdn/main22", 22, false),
    ]);
    assert_eq!(
        ordered.iter().map(|i| i.url.as_str()).collect::<Vec<_>>(),
        vec![
            "https://cdn/main22",
            "https://cdn/main4",
            "https://cdn/other",
            "https://cdn/zstd",
        ]
    );
}

#[tokio::test]
async fn main_package_fallback_downloads_next_candidate_after_http_404() {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::TcpListener;

    let raw = MiniProgramPackage::build_plain_wxapkg(&[
        (
            "/app-config.json",
            br#"{"entryPagePath":"pages/index/index","pages":["pages/index/index"]}"#,
        ),
        ("/app-service.js", b"Page({})"),
    ])
    .unwrap();
    let md5 = hex::encode(wechat_protocol::crypto::md5(&raw));
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();
    let served = raw.clone();
    let server = tokio::spawn(async move {
        for _ in 0..2 {
            let (mut socket, _) = listener.accept().await.unwrap();
            let mut buf = [0u8; 4096];
            let n = socket.read(&mut buf).await.unwrap();
            let request = String::from_utf8_lossy(&buf[..n]);
            if request.contains("/missing.wxapkg") {
                socket
                    .write_all(
                        b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                    )
                    .await
                    .unwrap();
            } else {
                let header = format!(
                    "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                    served.len()
                );
                socket.write_all(header.as_bytes()).await.unwrap();
                socket.write_all(&served).await.unwrap();
            }
        }
    });
    let candidate = |path: &str| DownloadUrlItem {
        url: format!("http://{address}{path}"),
        md5: md5.clone(),
        app_version: 1605,
        package_type: 22,
        ..Default::default()
    };
    let mut log = Vec::new();
    let (downloaded, resolved) = try_download_main_candidates(
        vec![candidate("/missing.wxapkg"), candidate("/usable.wxapkg")],
        1605,
        &mut log,
        None,
        std::sync::Arc::new(|| true),
    )
    .await
    .expect("the second candidate should succeed after the first returns 404");
    assert_eq!(downloaded, raw);
    assert_eq!(resolved, 1605);
    assert!(log.iter().any(|line| line.contains("HTTP 404")));
    server.await.unwrap();
}

#[test]
fn boot_html_loads_page_frame_html_and_subpackage_scripts() {
    let html_pkg = MiniProgramPackage::build_plain_wxapkg(&[
        (
            "/app-config.json",
            br#"{"entryPagePath":"page/index/index.html","pages":["page/index/index"]}"#,
        ),
        (
            "/page-frame.html",
            b"<html><head><script>window.__wxAppCode__['page/index/index.wxml']=function(){return {tag:'wx-view',children:['ok']};};</script></head></html>",
        ),
        (
            "/app-service.js",
            b"Page({data:{title:'hi'}});",
        ),
        (
            "/subPackages/app/page-frame.js",
            b"window.__wxAppCode__['subPackages/app/receipt/receipt.wxml']=function(){return {tag:'wx-view'};};",
        ),
        (
            "/subPackages/app/app-service.js",
            b"Page({data:{amount:'100'}});",
        ),
    ])
    .unwrap();
    let launch = MiniProgramLaunchContext {
        app_id: "wx_html_001".to_string(),
        title: Some("HTML Frame Test".to_string()),
        scene: scene::SINGLE_CHAT_CARD,
        ..Default::default()
    };
    let session = MiniProgramSession::from_local_bytes("s2".into(), launch, &html_pkg).unwrap();
    let (_, boot_bytes) = session.read_asset("/__boot__.html").unwrap();
    let boot = String::from_utf8(boot_bytes).unwrap();
    assert!(boot.contains("./__page_frame__.js"));
    assert!(boot.contains("./subPackages/app/page-frame.js"));
    assert!(boot.contains("./app-service.js"));
    assert!(boot.contains("./subPackages/app/app-service.js"));

    let (mime, pf_js) = session.read_asset("/__page_frame__.js").unwrap();
    assert!(mime.starts_with("application/javascript"));
    let pf_str = String::from_utf8(pf_js).unwrap();
    assert!(pf_str.contains("page/index/index.wxml"));
}

#[test]
fn http_request_parts_handle_get_query_and_form_urlencoded_post() {
    let mut get_url = url::Url::parse("https://api.example.com/jobs?v=1").unwrap();
    let get_data = serde_json::json!({ "page": 2, "city": "北京", "active": true });
    let (get_body, get_ct) = prepare_http_request_parts(&mut get_url, "GET", None, Some(&get_data));
    assert!(get_body.is_none());
    assert!(!get_ct);
    let pairs: std::collections::BTreeMap<String, String> =
        get_url.query_pairs().into_owned().collect();
    assert_eq!(pairs.get("v").map(String::as_str), Some("1"));
    assert_eq!(pairs.get("page").map(String::as_str), Some("2"));
    assert_eq!(pairs.get("city").map(String::as_str), Some("北京"));
    assert_eq!(pairs.get("active").map(String::as_str), Some("true"));

    let mut post_url = url::Url::parse("https://api.example.com/login").unwrap();
    let mut form_hdrs = serde_json::Map::new();
    form_hdrs.insert(
        "Content-Type".into(),
        serde_json::Value::String("application/x-www-form-urlencoded; charset=UTF-8".into()),
    );
    let post_data = serde_json::json!({ "code": "abc", "n": 42 });
    let (post_body, post_ct) =
        prepare_http_request_parts(&mut post_url, "POST", Some(&form_hdrs), Some(&post_data));
    assert!(!post_ct);
    let body_str = String::from_utf8(post_body.unwrap()).unwrap();
    assert!(body_str.contains("code=abc"));
    assert!(body_str.contains("n=42"));

    let mut json_url = url::Url::parse("https://api.example.com/decrypt").unwrap();
    let (json_body, json_ct) =
        prepare_http_request_parts(&mut json_url, "POST", None, Some(&post_data));
    assert!(json_ct);
    let parsed: serde_json::Value = serde_json::from_slice(&json_body.unwrap()).unwrap();
    assert_eq!(parsed["code"], "abc");
    assert_eq!(parsed["n"], 42);
}

#[test]
fn tab_bar_custom_and_window_skip_none() {
    let tb: wxapkg::TabBarConfig =
        serde_json::from_str(r#"{"custom":true,"list":[{"pagePath":"pages/home/home.html"}]}"#)
            .expect("tabBar");
    assert_eq!(tb.custom, Some(true));
    assert_eq!(tb.list.len(), 1);

    let win = wxapkg::WindowConfig {
        enable_pull_down_refresh: Some(true),
        ..Default::default()
    };
    let v = serde_json::to_value(&win).expect("serialize");
    let obj = v.as_object().expect("object");
    assert_eq!(
        obj.get("enablePullDownRefresh"),
        Some(&serde_json::json!(true))
    );
    assert!(!obj.contains_key("navigationBarTitleText"));
}

#[test]
fn disk_cache_saves_loads_verifies_md5_and_prunes_old_versions() {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_nanos();
    let root = std::env::temp_dir().join(format!("wx_mp_cache_test_{nanos}"));
    let cache = MiniProgramDiskCache::new(&root);

    let meta = MiniProgramMetadata {
        app_id: "wx_cache_demo".into(),
        username: "gh_cache_demo@app".into(),
        nickname: "缓存测试小程序".into(),
        icon_url: "https://example.com/icon.png".into(),
        app_version: 12,
        last_attr_version_b64: Some("AQID".into()),
        ..Default::default()
    };
    cache.save_attr(&meta).unwrap();

    let by_id = cache.load_attr(Some("wx_cache_demo"), None).unwrap();
    assert_eq!(by_id.metadata.nickname, "缓存测试小程序");
    assert_eq!(by_id.metadata.app_version, 12);
    assert_eq!(
        by_id.metadata.last_attr_version_b64.as_deref(),
        Some("AQID")
    );

    let by_user = cache.load_attr(None, Some("gh_cache_demo@app")).unwrap();
    assert_eq!(by_user.metadata.app_id, "wx_cache_demo");

    let pkg10 = b"wxapkg-v10";
    let pkg11 = b"wxapkg-v11";
    let pkg12 = b"wxapkg-v12";
    let md5_12 = hex::encode(wechat_protocol::crypto::md5(pkg12));
    cache
        .save_package_bytes("wx_cache_demo", 10, None, pkg10)
        .unwrap();
    cache
        .save_package_bytes("wx_cache_demo", 11, None, pkg11)
        .unwrap();
    cache
        .save_package_bytes("wx_cache_demo", 12, None, pkg12)
        .unwrap();

    // Oldest version (v10) is pruned because keep_versions == 2.
    assert!(cache
        .load_package_bytes("wx_cache_demo", 10, None, None)
        .is_none());
    assert_eq!(
        cache
            .load_package_bytes("wx_cache_demo", 12, None, Some(&md5_12))
            .as_deref(),
        Some(pkg12.as_slice())
    );
    assert_eq!(cache.latest_cached_version("wx_cache_demo"), Some(12));

    // MD5 mismatch rejects and removes corrupted file.
    assert!(cache
        .load_package_bytes(
            "wx_cache_demo",
            12,
            None,
            Some("00000000000000000000000000000000")
        )
        .is_none());
    assert!(cache
        .load_package_bytes("wx_cache_demo", 12, None, None)
        .is_none());

    let _ = std::fs::remove_dir_all(&root);
}

#[test]
fn legacy_empty_network_cache_requires_full_sync_but_explicit_empty_stays_denied() {
    let legacy: MiniProgramMetadata = serde_json::from_value(json!({
        "appId":"wx_unit","appVersion":42,"lastAttrVersionB64":"AQ==",
        "requestDomains":[],"wsRequestDomains":[],"uploadDomains":[],"downloadDomains":[]
    }))
    .unwrap();
    assert!(legacy.needs_network_sync());
    let kv = |key: &str, value: &str| {
        p::message(&[p::bytes(1, key.as_bytes()), p::bytes(2, value.as_bytes())]).unwrap()
    };
    let response = |network: &str| {
        p::message(&[
            p::bytes(1, &p::message(&[p::uint(1, 0)]).unwrap()),
            p::bytes(2, b"policy"),
            p::bytes(3, &kv("WxaAppVersionInfo", r#"{"AppVersion":42}"#)),
            p::bytes(3, &kv("WxaAppInfo", network)),
            p::bytes(5, b"wx_unit"),
        ])
        .unwrap()
    };
    let granted = protocol::decode_wxa_attr_sync_response(&response(
        r#"{"Network":{"RequestDomain":["https://api.example"],"DownloadDomain":["https://cdn.example"]}}"#,
    ))
    .unwrap();
    assert!(!granted.needs_network_sync());
    assert_eq!(granted.request_domains, ["https://api.example"]);
    assert_eq!(granted.download_domains, ["https://cdn.example"]);
    let empty = response(r#"{"Network":{"RequestDomain":[],"DownloadDomain":[]}}"#);
    for base in [None, Some(&granted)] {
        let denied = protocol::decode_wxa_attr_sync_response_merging(&empty, base).unwrap();
        let cached: MiniProgramMetadata =
            serde_json::from_slice(&serde_json::to_vec(&denied).unwrap()).unwrap();
        assert!(!cached.needs_network_sync());
        assert!(cached.request_domains.is_empty() && cached.download_domains.is_empty());
    }
}

#[test]
fn wxa_attr_sync_merging_preserves_cached_fields_and_updates_version() {
    use wechat_protocol::protobuf as p;

    let base = MiniProgramMetadata {
        app_id: "wx_merge".into(),
        username: "gh_merge@app".into(),
        nickname: "旧名称".into(),
        icon_url: "https://example.com/old.png".into(),
        app_version: 5,
        modules: vec![WxaModuleInfo {
            name: "__APP__".into(),
            md5: "oldmd5".into(),
            ..Default::default()
        }],
        ..Default::default()
    };

    let kv_ver = p::message(&[
        p::bytes(1, b"WxaAppVersionInfo"),
        p::bytes(
            2,
            br#"{"AppVersion":6,"VersionMD5":"newmd5","UseModule":true}"#,
        ),
    ])
    .unwrap();
    let base_resp = p::message(&[p::uint(1, 0)]).unwrap();
    let delta_resp = p::message(&[
        p::bytes(1, &base_resp),
        p::bytes(2, b"ver_token_6"),
        p::bytes(3, &kv_ver),
    ])
    .unwrap();

    let merged = protocol::decode_wxa_attr_sync_response_merging(&delta_resp, Some(&base)).unwrap();
    assert_eq!(merged.nickname, "旧名称");
    assert_eq!(merged.icon_url, "https://example.com/old.png");
    assert_eq!(merged.app_version, 6);
    assert_eq!(merged.version_md5, "newmd5");
    assert!(merged.use_module);
    assert!(merged.modules.is_empty());
    assert!(merged.last_attr_version_b64.is_some());
}

#[test]
fn mask_mobile_number_formats_standard_and_short_numbers() {
    assert_eq!(protocol::mask_mobile_number("17612341056"), "176****1056");
    assert_eq!(protocol::mask_mobile_number(" 13800138000 "), "138****8000");
    assert_eq!(protocol::mask_mobile_number("12345678"), "12****78");
    assert_eq!(protocol::mask_mobile_number("12345"), "12345");
    assert_eq!(protocol::mask_mobile_number(""), "");
}

#[test]
fn decode_js_operate_wx_data_decodes_scope_and_app_metadata() {
    use wechat_protocol::protobuf as p;

    let base_resp = p::message(&[p::uint(1, 0)]).unwrap();
    let jsapi_resp =
        p::message(&[p::uint(1, (-12000i64) as u64), p::bytes(2, b"need confirm")]).unwrap();
    let scope_info = p::message(&[
        p::bytes(1, b"scope.userPhoneNumber"),
        p::bytes(2, b"get phone number"),
    ])
    .unwrap();
    let full = p::message(&[
        p::bytes(1, &base_resp),
        p::bytes(2, &jsapi_resp),
        p::bytes(
            3,
            br#"{"data":{"mobile":"17612341056","code":"ph_code_1"}}"#,
        ),
        p::bytes(4, &scope_info),
        p::bytes(5, "测试小程序".as_bytes()),
        p::bytes(6, b"https://example.com/icon.png"),
    ])
    .unwrap();

    let decoded = protocol::decode_js_operate_wx_data_response(&full).unwrap();
    assert_eq!(decoded.errcode, -12000);
    assert_eq!(decoded.errmsg, "need confirm");
    assert_eq!(decoded.scope, "scope.userPhoneNumber");
    assert_eq!(decoded.scope_desc, "get phone number");
    assert_eq!(decoded.app_name, "测试小程序");
    assert_eq!(decoded.app_icon_url, "https://example.com/icon.png");
    assert!(decoded.data_utf8.contains("ph_code_1"));
}

#[tokio::test]
async fn phone_consent_is_single_use_and_local_packages_do_not_use_account_operations() {
    let launch = MiniProgramLaunchContext {
        app_id: "wx_offline".into(),
        local_wxapkg_base64: Some("offline_fixture".into()),
        ..Default::default()
    };
    let bytes = demo_pkg::build_demo_wxapkg_bytes().unwrap();
    let mut session = MiniProgramSession::from_local_bytes("local".into(), launch, &bytes).unwrap();
    session.pending_phone_auth = Some(PendingPhoneAuth::NeedsScopeConfirm {
        token: "current".into(),
        scope: "scope.userPhoneNumber".into(),
        is_realtime: false,
    });
    assert!(session.take_phone_auth("").is_none());
    assert!(session.take_phone_auth("previous").is_none());
    assert!(session.take_phone_auth("current").is_some());
    assert!(session.take_phone_auth("current").is_none());
    assert!(prepare_phone_auth(&session.launch, &session.metadata, None)
        .await
        .is_err());
    for method in [
        "login",
        "getSetting",
        "operateWXData",
        "requestPaymentPrepare",
        "requestPaymentPoll",
    ] {
        let result =
            invoke_stateless_bridge(&session.launch, &session.metadata, None, method, &json!({}))
                .await
                .unwrap();
        assert!(!result.ok, "{method}");
        assert!(result.result["errMsg"]
            .as_str()
            .unwrap()
            .contains("offline"));
    }
}

#[tokio::test]
async fn confirm_phone_auth_returns_ok_payload_or_user_deny() {
    let launch = MiniProgramLaunchContext {
        app_id: "wx_demo".into(),
        ..Default::default()
    };
    let pending_ok = PendingPhoneAuth::Ready {
        token: "tok_1".into(),
        payload: PhoneAuthPayload {
            code: "c_123".into(),
            encrypted_data: "enc_123".into(),
            iv: "iv_123".into(),
            cloud_id: "cid_123".into(),
        },
    };
    let allow_res = confirm_phone_auth(&launch, None, pending_ok.clone(), true).await;
    assert!(allow_res.ok);
    assert_eq!(allow_res.result["errMsg"], "getPhoneNumber:ok");
    assert_eq!(allow_res.result["code"], "c_123");
    assert_eq!(allow_res.result["encryptedData"], "enc_123");
    assert_eq!(allow_res.result["iv"], "iv_123");
    assert_eq!(allow_res.result["cloudID"], "cid_123");

    for payload in [
        PhoneAuthPayload::default(),
        PhoneAuthPayload {
            encrypted_data: "incomplete".into(),
            ..Default::default()
        },
        parse_phone_auth_data(r#"{"err_no":1001,"code":"not-issued"}"#).1,
        parse_phone_auth_data(r#"{"data":"{\"errcode\":2,\"code\":\"not-issued\"}"}"#).1,
    ] {
        let pending = PendingPhoneAuth::Ready {
            token: "invalid".into(),
            payload,
        };
        let invalid = confirm_phone_auth(&launch, None, pending, true).await;
        assert!(!invalid.ok && invalid.result.get("code").is_none());
    }
    let deny_res = confirm_phone_auth(&launch, None, pending_ok, false).await;
    assert!(!deny_res.ok);
    assert_eq!(deny_res.result["errMsg"], "getPhoneNumber:fail user deny");
    assert_eq!(deny_res.result["errno"], 1400001);

    let pending_scope = PendingPhoneAuth::NeedsScopeConfirm {
        token: "tok_2".into(),
        scope: "scope.userPhoneNumber".into(),
        is_realtime: true,
    };
    let scope_deny = confirm_phone_auth(&launch, None, pending_scope.clone(), false).await;
    assert!(!scope_deny.ok);
    assert_eq!(scope_deny.result["errMsg"], "getPhoneNumber:fail user deny");
    assert_eq!(scope_deny.result["errno"], 1400001);

    let scope_offline = confirm_phone_auth(&launch, None, pending_scope, true).await;
    assert!(!scope_offline.ok);
    assert_eq!(
        scope_offline.result["errMsg"],
        "getPhoneNumber:fail offline"
    );
}

#[test]
fn encode_js_get_user_wx_phone_request_omits_scope_opt_version_and_ext() {
    let acc = sample_account();
    let payload = br#"{"api_name":"webapi_getuserwxphone","with_credentials":true}"#;
    let raw =
        protocol::encode_js_get_user_wx_phone_request(&acc, "wx21c7506e98a2fe75", payload).unwrap();
    let fields = wechat_protocol::protobuf::decode(&raw).unwrap();
    let nums: Vec<u32> = fields.iter().map(|f| f.number).collect();
    assert_eq!(nums, vec![1, 2, 3]);

    let profile = protocol::DownloadRequestProfile {
        client_version: Some(protocol::WXA_MAC_CLIENT_VERSION),
        device_type: Some(protocol::WXA_MAC_DEVICE_TYPE.to_string()),
        session_key_mode: protocol::SessionKeyMode::Literal,
        ..Default::default()
    };
    let raw_mac = protocol::encode_js_get_user_wx_phone_request_with_profile(
        &acc,
        "wx21c7506e98a2fe75",
        payload,
        &profile,
    )
    .unwrap();
    let mac_fields = wechat_protocol::protobuf::decode(&raw_mac).unwrap();
    let mac_nums: Vec<u32> = mac_fields.iter().map(|f| f.number).collect();
    assert_eq!(mac_nums, vec![1, 2, 3]);
    let base_bytes = wechat_protocol::protobuf::optional_data(&mac_fields, 1)
        .unwrap()
        .unwrap();
    let base_fields = wechat_protocol::protobuf::decode(base_bytes).unwrap();
    assert_eq!(
        wechat_protocol::protobuf::optional_data(&base_fields, 1).unwrap(),
        Some(b"sessionkey".as_slice())
    );
    assert_eq!(
        wechat_protocol::protobuf::optional_data(&base_fields, 5).unwrap(),
        Some(protocol::WXA_MAC_DEVICE_TYPE.as_bytes())
    );
}

#[test]
fn encode_js_operate_wx_data_request_sets_opt_zero_without_scope_and_one_with_scope() {
    let acc = sample_account();
    let payload = br#"{"api_name":"webapi_getuserinfo","with_credentials":true}"#;
    let raw_no_scope =
        protocol::encode_js_operate_wx_data_request(&acc, "wx_demo", payload, None, 0, 1001)
            .unwrap();
    let f0 = wechat_protocol::protobuf::decode(&raw_no_scope).unwrap();
    assert_eq!(
        wechat_protocol::protobuf::optional_data(&f0, 4).unwrap(),
        None
    );
    let opt0 = f0.iter().find(|f| f.number == 5).map(|f| match f.value {
        wechat_protocol::protobuf::Value::Varint(v) => v,
        _ => 999,
    });
    assert_eq!(opt0, Some(0));

    let raw_with_scope = protocol::encode_js_operate_wx_data_request(
        &acc,
        "wx_demo",
        payload,
        Some("scope.userInfo"),
        0,
        1001,
    )
    .unwrap();
    let f1 = wechat_protocol::protobuf::decode(&raw_with_scope).unwrap();
    assert_eq!(
        wechat_protocol::protobuf::optional_data(&f1, 4).unwrap(),
        Some(b"scope.userInfo".as_slice())
    );
    let opt1 = f1.iter().find(|f| f.number == 5).map(|f| match f.value {
        wechat_protocol::protobuf::Value::Varint(v) => v,
        _ => 999,
    });
    assert_eq!(opt1, Some(1));
}

#[tokio::test]
async fn prepare_phone_auth_for_open_type_demo_supports_standard_and_realtime() {
    let launch = MiniProgramLaunchContext {
        app_id: "wx_demo".into(),
        is_built_in_demo: true,
        ..Default::default()
    };
    let meta = MiniProgramMetadata {
        app_id: "wx_demo".into(),
        nickname: "Demo".into(),
        ..Default::default()
    };
    let (ui_std, pending_std) = prepare_phone_auth_for_open_type(&launch, &meta, None, false)
        .await
        .unwrap();
    assert_eq!(ui_std["errMsg"], "getPhoneNumberPrepare:ok");
    assert!(!pending_std.token().is_empty());

    let (ui_rt, pending_rt) = prepare_phone_auth_for_open_type(&launch, &meta, None, true)
        .await
        .unwrap();
    assert_eq!(ui_rt["errMsg"], "getPhoneNumberPrepare:ok");
    assert!(!pending_rt.token().is_empty());
}

#[test]
fn parse_phone_auth_data_handles_double_encoded_cgi_1141_and_nested_shapes() {
    let official_cgi_shape = r#"{"data":"{\"mobile\":\"17612341056\",\"need_auth\":true,\"allow_send_sms\":true}","code":"c_real","encryptedData":"enc_real","iv":"iv_real","cloud_id":"cid_real"}"#;
    let (mobile, payload) = parse_phone_auth_data(official_cgi_shape);
    assert_eq!(mobile, "17612341056");
    assert_eq!(protocol::mask_mobile_number(&mobile), "176****1056");
    assert_eq!(payload.code, "c_real");
    assert_eq!(payload.encrypted_data, "enc_real");
    assert_eq!(payload.iv, "iv_real");
    assert_eq!(payload.cloud_id, "cid_real");

    let nested_shape = r#"{"data":{"mobile":"13800138000","code":"c_nested","encryptedData":"enc_nested","iv":"iv_nested"}}"#;
    let (m2, p2) = parse_phone_auth_data(nested_shape);
    assert_eq!(m2, "13800138000");
    assert_eq!(p2.code, "c_nested");
    assert_eq!(p2.encrypted_data, "enc_nested");
    assert_eq!(p2.iv, "iv_nested");
}

pub(crate) fn sample_account() -> AccountState {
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
fn wxa_get_auth_info_cgi_1115_round_trip() {
    let acc = sample_account();
    let req =
        protocol::encode_wxa_get_auth_info_request(&acc, "wx1234567890abcdef", Some("gh_test"))
            .unwrap();
    let req_fields = p::decode(&req).unwrap();
    assert_eq!(
        p::optional_data(&req_fields, 2).unwrap().unwrap(),
        b"wx1234567890abcdef"
    );
    assert_eq!(
        p::optional_data(&req_fields, 3).unwrap().unwrap(),
        b"gh_test"
    );

    let base_resp = p::message(&[p::uint(1, 0), p::bytes(2, b"")]).unwrap();
    let js_resp = p::message(&[p::uint(1, 0), p::bytes(2, b"ok")]).unwrap();
    let item1 = p::message(&[
        p::bytes(1, b"scope.userInfo"),
        p::bytes(2, "用户信息".as_bytes()),
        p::uint(3, 1),
    ])
    .unwrap();
    let item2 = p::message(&[
        p::bytes(1, b"scope.userLocation"),
        p::bytes(2, "地理位置".as_bytes()),
        p::uint(3, 2),
    ])
    .unwrap();
    let resp = p::message(&[
        p::bytes(1, &base_resp),
        p::bytes(2, &js_resp),
        p::bytes(3, &item1),
        p::bytes(3, &item2),
    ])
    .unwrap();

    let decoded = protocol::decode_wxa_get_auth_info_response(&resp).unwrap();
    assert_eq!(decoded.errcode, 0);
    assert_eq!(decoded.items.len(), 2);
    assert_eq!(decoded.items[0].scope, "scope.userInfo");
    assert_eq!(decoded.items[0].state, 1);
    assert_eq!(decoded.items[1].scope, "scope.userLocation");
    assert_eq!(decoded.items[1].state, 2);
}

#[test]
fn js_refresh_session_cgi_1196_round_trip() {
    let acc = sample_account();
    let req = protocol::encode_js_refresh_session_request(&acc, "wx123", 0, 1001).unwrap();
    let req_fields = p::decode(&req).unwrap();
    assert_eq!(p::optional_data(&req_fields, 2).unwrap().unwrap(), b"wx123");

    let base_resp = p::message(&[p::uint(1, 0), p::bytes(2, b"")]).unwrap();
    let js_resp = p::message(&[p::uint(1, 0), p::bytes(2, b"ok")]).unwrap();
    let resp = p::message(&[
        p::bytes(1, &base_resp),
        p::bytes(2, &js_resp),
        p::uint(3, 7200),
    ])
    .unwrap();
    let decoded = protocol::decode_js_refresh_session_response(&resp).unwrap();
    assert_eq!(decoded.errcode, 0);
    assert_eq!(decoded.session_expire_in, 7200);
}

#[test]
fn js_authorize_and_confirm_cgi_1157_1158_round_trip() {
    let acc = sample_account();
    let scopes = vec!["scope.userLocation".to_string()];
    let req1157 = protocol::encode_js_authorize_request(&acc, "wx_auth", &scopes, 0, 1001).unwrap();
    let f1157 = p::decode(&req1157).unwrap();
    assert_eq!(p::optional_data(&f1157, 2).unwrap().unwrap(), b"wx_auth");
    assert_eq!(
        p::optional_data(&f1157, 3).unwrap().unwrap(),
        b"scope.userLocation"
    );

    let base_resp = p::message(&[p::uint(1, 0), p::bytes(2, b"")]).unwrap();
    let js_need = p::message(&[p::uint(1, (-12000i64) as u64), p::bytes(2, b"confirm")]).unwrap();
    let scope_item = p::message(&[
        p::bytes(1, b"scope.userLocation"),
        p::bytes(2, "你的地理位置".as_bytes()),
        p::uint(3, 0),
    ])
    .unwrap();
    let resp1157 = p::message(&[
        p::bytes(1, &base_resp),
        p::bytes(2, &js_need),
        p::bytes(3, &scope_item),
        p::bytes(4, "测试".as_bytes()),
        p::bytes(5, b"https://example.com/a.png"),
    ])
    .unwrap();
    let dec1157 = protocol::decode_js_authorize_response(&resp1157).unwrap();
    assert_eq!(dec1157.errcode, -12000);
    assert_eq!(dec1157.scopes[0].scope_desc, "你的地理位置");
    assert_eq!(dec1157.app_name, "测试");

    let req1158 =
        protocol::encode_js_authorize_confirm_request(&acc, "wx_auth", &scopes, 1, 0, 1001)
            .unwrap();
    let f1158 = p::decode(&req1158).unwrap();
    assert!(matches!(
        p::optional(&f1158, 4).unwrap(),
        Some(p::Value::Varint(1))
    ));

    let js_ok = p::message(&[p::uint(1, 0), p::bytes(2, b"ok")]).unwrap();
    let resp1158 = p::message(&[p::bytes(1, &base_resp), p::bytes(2, &js_ok)]).unwrap();
    let (code, msg) = protocol::decode_js_authorize_confirm_response(&resp1158).unwrap();
    assert_eq!(code, 0);
    assert_eq!(msg, "ok");
}

#[tokio::test]
async fn stateless_bridge_demo_auth_and_session_methods() {
    let launch = MiniProgramLaunchContext {
        app_id: "wx_demo".into(),
        is_built_in_demo: true,
        ..Default::default()
    };
    let meta = MiniProgramMetadata::default();
    let gs = invoke_stateless_bridge(&launch, &meta, None, "getSetting", &serde_json::json!({}))
        .await
        .unwrap();
    assert!(gs.ok);
    assert_eq!(gs.result["errMsg"], "getSetting:ok");

    let cs = invoke_stateless_bridge(&launch, &meta, None, "checkSession", &serde_json::json!({}))
        .await
        .unwrap();
    assert!(cs.ok);
    assert_eq!(cs.result["errMsg"], "checkSession:ok");

    let az = invoke_stateless_bridge(
        &launch,
        &meta,
        None,
        "authorize",
        &serde_json::json!({ "scope": "scope.userLocation" }),
    )
    .await
    .unwrap();
    assert!(az.ok);
    assert_eq!(az.result["errMsg"], "authorize:ok");

    let azc_deny = invoke_stateless_bridge(
        &launch,
        &meta,
        None,
        "authorizeConfirm",
        &serde_json::json!({ "scope": "scope.userLocation", "allow": false }),
    )
    .await
    .unwrap();
    assert!(!azc_deny.ok);
}

#[test]
fn runtime_js_contains_core_framework_apis() {
    assert!(RUNTIME_JS.contains("createEventChannel"));
    assert!(RUNTIME_JS.contains("createIntersectionObserver"));
    assert!(RUNTIME_JS.contains("arrayBufferToBase64"));
    assert!(RUNTIME_JS.contains("detachComponentInstance"));
    assert!(!RUNTIME_JS.contains("new Proxy(wxBase"));
}

#[test]
fn css_engine_and_app_config_support_v2_scoping_and_darkmode() {
    let cfg: crate::wxapkg::AppConfig =
        serde_json::from_str(r#"{"pages":["pages/index/index"],"style":"v2","darkmode":true}"#)
            .unwrap();
    assert_eq!(cfg.style.as_deref(), Some("v2"));
    assert_eq!(cfg.darkmode, Some(true));

    assert!(RUNTIME_JS.contains("__convertRpxToVw__"));
    assert!(RUNTIME_JS.contains("getComponentStyleIsolation"));
    assert!(RUNTIME_JS.contains("rewriteClassForScope"));
    assert!(RUNTIME_JS.contains("loadFontFace"));
    assert!(RUNTIME_JS.contains("wx-swiper-dots"));

    let html = crate::build_boot_html(
        &crate::MiniProgramPackage {
            app_id: "wx_css_test".into(),
            files: Default::default(),
            config: cfg,
        },
        &crate::MiniProgramLaunchContext::default(),
    );
    assert!(html.contains("wx-button::after"));
    assert!(html.contains(r#"html[data-wx-style="v2"]"#));
    assert!(html.contains(".wx-checkbox-input"));
}

#[test]
fn parses_separated_plugin_list_from_wxa_attr() {
    let mut meta = crate::MiniProgramMetadata::default();
    crate::protocol::apply_attr_kv(
        &mut meta,
        "WxaAppVersionInfo",
        r#"{
            "AppVersion": 42,
            "VersionMD5": "deadbeef",
            "separated_plugin_list": [
                {
                    "provider": "wx41f6784ad4052201",
                    "inner_version": 12,
                    "md5": "plugmd5",
                    "prefix_path": "__plugin__/wx41f6784ad4052201"
                }
            ]
        }"#,
    );
    assert_eq!(meta.app_version, 42);
    assert_eq!(meta.plugins.len(), 1);
    assert_eq!(meta.plugins[0].provider, "wx41f6784ad4052201");
    assert_eq!(meta.plugins[0].inner_version, 12);
    assert_eq!(meta.plugins[0].md5, "plugmd5");
}

#[test]
fn merge_plugin_and_boot_script_groups_order_plugins_before_main_service() {
    let mut main_pkg = crate::MiniProgramPackage {
        app_id: "wxmain".into(),
        files: Default::default(),
        config: Default::default(),
    };
    main_pkg
        .files
        .insert("/page-frame.js".into(), b"/*main pf*/".to_vec());
    main_pkg
        .files
        .insert("/app-service.js".into(), b"/*main svc*/".to_vec());

    let mut plug_pkg = crate::MiniProgramPackage {
        app_id: "wxplug".into(),
        files: Default::default(),
        config: Default::default(),
    };
    plug_pkg
        .files
        .insert("/pageframe.js".into(), b"/*plug pf*/".to_vec());
    plug_pkg
        .files
        .insert("/appservice.js".into(), b"/*plug svc*/".to_vec());

    main_pkg.merge_plugin("wxplug", plug_pkg);
    assert!(main_pkg
        .get_file("/__plugins__/wxplug/appservice.js")
        .is_some());

    let (view_scripts, service_scripts) = crate::runtime::collect_boot_script_groups(&main_pkg);
    let plug_pf_idx = view_scripts
        .iter()
        .position(|s| s == "./__plugins__/wxplug/pageframe.js")
        .unwrap();
    let main_pf_idx = view_scripts
        .iter()
        .position(|s| s == "./page-frame.js")
        .unwrap();
    assert!(main_pf_idx < plug_pf_idx);

    let plug_svc_idx = service_scripts
        .iter()
        .position(|s| s == "./__plugins__/wxplug/appservice.js")
        .unwrap();
    let main_svc_idx = service_scripts
        .iter()
        .position(|s| s == "./app-service.js")
        .unwrap();
    assert!(plug_svc_idx < main_svc_idx);
}

#[test]
fn collect_subpackage_script_groups_returns_lazy_chunks() {
    let mut pkg = crate::MiniProgramPackage {
        app_id: "wxsub".into(),
        files: Default::default(),
        config: Default::default(),
    };
    pkg.files
        .insert("/pkgA/webview.app.js".into(), b"/*wv*/".to_vec());
    pkg.files
        .insert("/pkgA/chunk_1.webview.js".into(), b"/*wv1*/".to_vec());
    pkg.files
        .insert("/pkgA/common.app.js".into(), b"/*cmn*/".to_vec());
    pkg.files
        .insert("/pkgA/appservice.app.js".into(), b"/*svc*/".to_vec());
    pkg.files
        .insert("/pkgA/chunk_1.appservice.js".into(), b"/*svc1*/".to_vec());

    let (view, svc) = crate::runtime::collect_subpackage_script_groups(&pkg, "/pkgA/");
    assert_eq!(
        view,
        vec!["./pkgA/webview.app.js", "./pkgA/chunk_1.webview.js"]
    );
    assert_eq!(
        svc,
        vec![
            "./pkgA/common.app.js",
            "./pkgA/appservice.app.js",
            "./pkgA/chunk_1.appservice.js"
        ]
    );
}

#[test]
fn base_css_uses_content_box_by_default_and_get_user_profile_fallback_works() {
    let html = crate::build_boot_html(
        &crate::MiniProgramPackage {
            app_id: "wx_box_test".into(),
            files: Default::default(),
            config: Default::default(),
        },
        &crate::MiniProgramLaunchContext::default(),
    );
    assert!(!html.contains("*, *::before, *::after { box-sizing: border-box;"));

    let rt = tokio::runtime::Runtime::new().unwrap();
    let launch = crate::MiniProgramLaunchContext {
        is_built_in_demo: true,
        account_display_name: Some("小美测试".into()),
        ..Default::default()
    };
    let meta = crate::MiniProgramMetadata::default();
    let res = rt
        .block_on(crate::invoke_stateless_bridge(
            &launch,
            &meta,
            None,
            "getUserProfile",
            &serde_json::json!({ "desc": "用于展示用户头像" }),
        ))
        .unwrap();
    assert!(res.ok);
    assert_eq!(res.result["errMsg"], "getUserProfile:ok");
    assert_eq!(res.result["userInfo"]["nickName"], "小美测试");
    assert!(res.result["rawData"].as_str().unwrap().contains("小美测试"));
}

#[test]
fn custom_tabbar_is_fixed_overlay_and_runtime_supports_location_and_definition_filter() {
    let html = crate::build_boot_html(
        &crate::MiniProgramPackage {
            app_id: "wx_luckin_test".into(),
            files: Default::default(),
            config: Default::default(),
        },
        &crate::MiniProgramLaunchContext::default(),
    );
    assert!(html.contains("#__wx_custom_tabbar__ { position: fixed; left: 0; right: 0; bottom: 0;"));
    assert!(html.contains("#__wx_page_root__ { display: contents; }"));
    assert!(html.contains(
        "#__wx_page_root__ > wx-page { display: block; width: 100%; min-height: 100%; }"
    ));
    assert!(RUNTIME_JS.contains("applyDefinitionFilters"));
    assert!(RUNTIME_JS.contains("getFuzzyLocation"));
    assert!(RUNTIME_JS.contains("onLocationChange"));
    assert!(RUNTIME_JS.contains("getExptInfoSync"));
}

#[test]
fn wxa_attr_sync_extracts_appid_from_wxa_app_info_and_small_head_icon() {
    use wechat_protocol::protobuf as p;

    let base_ok = p::message(&[p::uint(1, 0), p::bytes(2, b"")]).unwrap();
    let kv_nick = p::message(&[
        p::bytes(1, b"NickName"),
        p::bytes(2, "假装情侣匹配 | 恋恋扩列处 cp".as_bytes()),
    ])
    .unwrap();
    let kv_icon = p::message(&[
        p::bytes(1, b"SmallHeadImgUrl"),
        p::bytes(2, b"https://wx.qlogo.cn/mmhead/small.png"),
    ])
    .unwrap();
    let kv_app_info = p::message(&[
        p::bytes(1, b"WxaAppInfo"),
        p::bytes(
            2,
            br#"{"Appid":"wx1122334455667788","AppServiceType":0,"RequestDomain":["https://api.example.com"]}"#,
        ),
    ])
    .unwrap();
    let reply = p::message(&[
        p::bytes(1, &base_ok),
        p::bytes(2, b"ver2"),
        p::bytes(3, &kv_nick),
        p::bytes(3, &kv_icon),
        p::bytes(3, &kv_app_info),
        p::bytes(4, b"gh_123456789abc@app"),
    ])
    .unwrap();

    let meta = crate::protocol::decode_wxa_attr_sync_response(&reply).expect("decode WxaAppInfo");
    assert_eq!(meta.app_id, "wx1122334455667788");
    assert_eq!(meta.username, "gh_123456789abc@app");
    assert_eq!(meta.nickname, "假装情侣匹配 | 恋恋扩列处 cp");
    assert_eq!(meta.icon_url, "https://wx.qlogo.cn/mmhead/small.png");
    assert_eq!(
        meta.request_domains,
        vec!["https://api.example.com".to_string()]
    );
}

#[test]
fn get_wxa_usage_record_filters_non_appid_field6() {
    use wechat_protocol::protobuf as p;

    let base_ok = p::message(&[p::uint(1, 0), p::bytes(2, b"")]).unwrap();
    let js_ok = p::message(&[p::uint(1, 0), p::bytes(2, b"")]).unwrap();
    let item_valid = p::message(&[
        p::bytes(1, b"gh_valid@app"),
        p::uint(2, 1700000000),
        p::uint(3, 0),
        p::bytes(6, b"wxabcdef1234567890"),
        p::uint(7, 12),
    ])
    .unwrap();
    let item_non_appid = p::message(&[
        p::bytes(1, b"gh_ctx@app"),
        p::uint(2, 1700000001),
        p::uint(3, 0),
        p::bytes(6, b"third_party_ctx_json"),
    ])
    .unwrap();
    let reply = p::message(&[
        p::bytes(1, &base_ok),
        p::bytes(2, &js_ok),
        p::bytes(4, &item_valid),
        p::bytes(4, &item_non_appid),
    ])
    .unwrap();

    let list = crate::protocol::decode_get_wxa_usage_record_response(&reply).expect("decode usage");
    assert_eq!(list.recent.len(), 2);
    // Sorted by update_time descending: gh_ctx@app (1700000001) precedes gh_valid@app (1700000000)
    assert_eq!(list.recent[0].username, "gh_ctx@app");
    assert_eq!(list.recent[0].app_id, "");
    assert_eq!(list.recent[1].username, "gh_valid@app");
    assert_eq!(list.recent[1].app_id, "wxabcdef1234567890");
}

#[test]
fn get_wxa_usage_record_sorts_descending_and_deduplicates_recent() {
    use wechat_protocol::protobuf as p;

    let base_ok = p::message(&[p::uint(1, 0), p::bytes(2, b"")]).unwrap();
    let js_ok = p::message(&[p::uint(1, 0), p::bytes(2, b"")]).unwrap();
    let old_a = p::message(&[
        p::bytes(1, b"gh_a@app"),
        p::uint(2, 100),
        p::uint(3, 0),
        p::bytes(6, b"wx1111111111111111"),
    ])
    .unwrap();
    let mid_b = p::message(&[
        p::bytes(1, b"gh_b@app"),
        p::uint(2, 200),
        p::uint(3, 0),
        p::bytes(6, b"wx2222222222222222"),
    ])
    .unwrap();
    let newer_a = p::message(&[p::bytes(1, b"gh_a@app"), p::uint(2, 300), p::uint(3, 0)]).unwrap();
    let reply = p::message(&[
        p::bytes(1, &base_ok),
        p::bytes(2, &js_ok),
        p::bytes(4, &old_a),
        p::bytes(4, &mid_b),
        p::bytes(4, &newer_a),
    ])
    .unwrap();

    let list = crate::protocol::decode_get_wxa_usage_record_response(&reply).expect("decode");
    assert_eq!(list.recent.len(), 2);
    assert_eq!(list.recent[0].username, "gh_a@app");
    assert_eq!(list.recent[0].update_time, 300);
    assert_eq!(list.recent[0].app_id, "wx1111111111111111");
    assert_eq!(list.recent[1].username, "gh_b@app");
    assert_eq!(list.recent[1].update_time, 200);
}

#[test]
fn base_css_uses_wx_base_layer_and_runtime_suppresses_scroll_restore_events() {
    use crate::runtime::{build_boot_html, RUNTIME_JS};

    let html = build_boot_html(
        &crate::MiniProgramPackage {
            app_id: "wxcss".into(),
            files: Default::default(),
            config: Default::default(),
        },
        &crate::MiniProgramLaunchContext::default(),
    );

    let layer_start = html.find("@layer wx-base {").expect("wx-base layer");
    let v2_btn = html
        .find(r#":where(html[data-wx-style="v2"]) wx-button {"#)
        .expect("v2 button rule");
    let v2_plain = html
        .find(r#":where(html[data-wx-style="v2"]) wx-button[plain] {"#)
        .expect("v2 plain button rule");
    let tap_cursor = html
        .find(r#"[data-wx-tap="true"] { cursor: pointer; }"#)
        .expect("tap cursor rule");
    let hidden_rule = html
        .find("[hidden] { display: none !important; }")
        .expect("hidden rule");
    let page_root_rule = html
        .find("#__wx_page_root__ { display: contents; }")
        .expect("page root rule");

    assert!(layer_start < v2_btn);
    assert!(layer_start < v2_plain);
    assert!(layer_start < tap_cursor);
    assert!(v2_btn < hidden_rule);
    assert!(hidden_rule < page_root_rule);

    assert!(RUNTIME_JS.contains("__wxRestoreScroll"));
    assert!(RUNTIME_JS.contains("restoreSuppress"));
    assert!(RUNTIME_JS.contains("winScrollRestoreSuppress"));
    assert!(RUNTIME_JS.contains("data-wx-tap"));
}

#[tokio::test]
async fn get_setting_includes_subscriptions_setting_when_requested() {
    use serde_json::json;

    let html = crate::runtime::build_boot_html(
        &crate::MiniProgramPackage {
            app_id: "wxsub".into(),
            files: Default::default(),
            config: Default::default(),
        },
        &crate::MiniProgramLaunchContext::default(),
    );
    assert!(html.contains("wx-root-portal, wx-slot { display: contents; }"));
    assert!(crate::runtime::RUNTIME_JS.contains("var privacySettingState ="));
    assert!(crate::runtime::RUNTIME_JS.contains("var subscriptionItemSettings ="));

    let launch = crate::MiniProgramLaunchContext {
        is_built_in_demo: true,
        ..Default::default()
    };
    let meta = crate::MiniProgramMetadata {
        app_id: "wxsub".into(),
        ..Default::default()
    };

    let res = crate::invoke_stateless_bridge(
        &launch,
        &meta,
        None,
        "getSetting",
        &json!({ "withSubscriptions": true }),
    )
    .await
    .expect("getSetting handled");
    assert!(res.ok);
    assert_eq!(res.result["authSetting"]["scope.userInfo"], true);
    assert_eq!(res.result["subscriptionsSetting"]["mainSwitch"], true);
    assert!(res.result["subscriptionsSetting"]["itemSettings"].is_object());
}

#[test]
fn boot_script_groups_include_subpackage_lazy_webview_and_runtime_guards() {
    let mut files = std::collections::BTreeMap::new();
    files.insert("/app-wxss.js".to_string(), b"/* main view */".to_vec());
    files.insert("/app-service.js".to_string(), b"/* main svc */".to_vec());
    files.insert(
        "/subLazy/webview.app.js".to_string(),
        b"/* sub view */".to_vec(),
    );
    files.insert(
        "/subLazy/chunk_0.webview.js".to_string(),
        b"/* sub chunk0 */".to_vec(),
    );
    files.insert(
        "/subLazy/appservice.app.js".to_string(),
        b"/* sub svc */".to_vec(),
    );
    let pkg = crate::MiniProgramPackage {
        app_id: "wxlazy".to_string(),
        files,
        config: Default::default(),
    };
    let (views, services) = crate::runtime::collect_boot_script_groups(&pkg);
    assert!(views.contains(&"./subLazy/webview.app.js".to_string()));
    assert!(views.contains(&"./subLazy/chunk_0.webview.js".to_string()));
    assert!(services.contains(&"./subLazy/appservice.app.js".to_string()));
    assert!(crate::runtime::RUNTIME_JS.contains("withViewWxmlContext"));
    assert!(crate::runtime::RUNTIME_JS.contains("subPackageEvalChain"));
    assert!(crate::runtime::RUNTIME_JS.contains("isTabBarPage"));
    assert!(crate::runtime::RUNTIME_JS.contains("createRewardedVideoAd"));
    assert!(crate::runtime::RUNTIME_JS.contains("mergePageDef"));
    assert!(crate::runtime::RUNTIME_JS.contains("invokeWxsEventHandler"));
    assert!(crate::runtime::RUNTIME_JS.contains("pageConfigs"));
    assert!(crate::runtime::RUNTIME_JS.contains("diagnosticLog"));

    let html = crate::runtime::build_boot_html(
        &pkg,
        &crate::MiniProgramLaunchContext {
            app_id: "wxlazy".to_string(),
            ..Default::default()
        },
    );
    let layer_end = html.find("[hidden] { display: none !important; }").unwrap();
    let tap_rule = html
        .find("[data-wx-tap=\"true\"] { cursor: pointer; }")
        .unwrap();
    assert!(
        tap_rule > layer_end,
        "[data-wx-tap=\"true\"] cursor rule must be unlayered outside @layer wx-base"
    );
}

#[test]
fn batch_wxa_attr_sync_and_short_link_and_usage_codecs() {
    use wechat_protocol::{protobuf as p, AccountState};

    let acct = AccountState {
        schema: 1,
        device: wechat_protocol::DeviceProfile {
            device_id: vec![b'A'; 16],
            device_type: "synthetic-device".into(),
            client_version: -227271398,
        },
        uin: 12345,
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
    };

    let batch_req = crate::protocol::encode_batch_wxa_attr_sync_request(
        &acct,
        &[
            crate::BatchWxaAttrSyncReqItem {
                username: Some("gh_abc@app".into()),
                app_id: None,
                last_attr_version: None,
            },
            crate::BatchWxaAttrSyncReqItem {
                username: None,
                app_id: Some("wx999".into()),
                last_attr_version: Some(b"v1".to_vec()),
            },
        ],
    )
    .expect("encode batchwxaattrsync");
    let fields = p::decode(&batch_req).unwrap();
    assert_eq!(fields.iter().filter(|f| f.number == 2).count(), 2);

    let kv = p::message(&[
        p::bytes(1, b"WxaAppInfo"),
        p::bytes(
            2,
            br#"{"Appid":"wx999","RequestDomain":["https://api.example.com"],"WsRequestDomain":["wss://ws.example.com"],"UploadDomain":["https://up.example.com"],"DownloadDomain":["https://dl.example.com"]}"#,
        ),
    ])
    .unwrap();
    let entry = p::message(&[
        p::bytes(1, b"gh_abc@app"),
        p::bytes(2, b"ver2"),
        p::bytes(3, &kv),
        p::bytes(4, b"wx999"),
    ])
    .unwrap();
    let resp = p::message(&[
        p::bytes(1, &p::message(&[p::uint(1, 0)]).unwrap()),
        p::bytes(2, &entry),
    ])
    .unwrap();
    let metas = crate::protocol::decode_batch_wxa_attr_sync_response(&resp).unwrap();
    assert_eq!(metas.len(), 1);
    assert_eq!(metas[0].app_id, "wx999");
    assert_eq!(metas[0].ws_request_domains, vec!["wss://ws.example.com"]);
    assert_eq!(metas[0].upload_domains, vec!["https://up.example.com"]);
    assert_eq!(metas[0].download_domains, vec!["https://dl.example.com"]);

    let sl_req =
        crate::protocol::encode_check_short_link_request(&acct, "#小程序://测试/abc", 1007, 0)
            .unwrap();
    assert!(!sl_req.is_empty());
    let usage_req = crate::protocol::encode_update_wxa_usage_record_request(
        &acct,
        "gh_abc@app",
        0,
        2,
        1001,
        false,
    )
    .unwrap();
    assert!(!usage_req.is_empty());
    {
        let f = wechat_protocol::protobuf::decode(&usage_req).unwrap();
        let varint_tag = |tag: u32| -> Option<u64> {
            f.iter().find(|x| x.number == tag).and_then(|x| match x.value {
                p::Value::Varint(v) => Some(v),
                _ => None,
            })
        };
        assert_eq!(varint_tag(2), Some(1001));
        assert_eq!(varint_tag(3), Some(0)); // isFromBackground
        assert_eq!(varint_tag(4), Some(0)); // versionType
        assert_eq!(varint_tag(5), Some(2)); // recordType
        assert_eq!(varint_tag(6), Some(1)); // opType=add
        assert_eq!(
            wechat_protocol::protobuf::optional_data(&f, 7).unwrap(),
            Some(&b"gh_abc@app"[..])
        );
        assert_eq!(varint_tag(8), Some(0)); // reason
    }
    let del_usage_req = crate::protocol::encode_update_wxa_usage_record_request(
        &acct,
        "gh_abc@app",
        0,
        1,
        1001,
        true,
    )
    .unwrap();
    {
        let f = wechat_protocol::protobuf::decode(&del_usage_req).unwrap();
        let varint_tag = |tag: u32| -> Option<u64> {
            f.iter().find(|x| x.number == tag).and_then(|x| match x.value {
                p::Value::Varint(v) => Some(v),
                _ => None,
            })
        };
        assert_eq!(varint_tag(5), Some(1)); // recordType=recent
        assert_eq!(varint_tag(6), Some(2)); // opType=delete
        assert_eq!(varint_tag(8), Some(1)); // reason=1
    }
    let preverify_req = crate::protocol::encode_jsapi_preverify_request(
        &acct,
        "wx999",
        "https://servicewechat.com/wx999",
        &["scanCode".into()],
        1001,
    )
    .unwrap();
    assert!(!preverify_req.is_empty());

    let base_req = wechat_protocol::wire::base_request(&acct.device, acct.uin, 0).unwrap();
    let biz_req = crate::protocol::encode_launch_business_wxaapp_request(
        &base_req,
        "wxpay_bill",
        "from=bill",
        "wx1234567890abcdef",
        "",
        1,
    )
    .unwrap();
    let bf = p::decode(&biz_req).unwrap();
    assert_eq!(
        bf.iter()
            .find(|f| f.number == 2)
            .and_then(|f| match &f.value {
                p::Value::Bytes(b) => std::str::from_utf8(b).ok(),
                _ => None,
            }),
        Some("wxpay_bill")
    );

    let lite = p::message(&[
        p::bytes(1, b"wxalite_bill"),
        p::bytes(2, b"pages/detail/index"),
        p::bytes(3, b"tab=all"),
    ])
    .unwrap();
    let err_info = p::message(&[p::uint(1, 0), p::bytes(2, b"ok")]).unwrap();
    let biz_resp = p::message(&[
        p::bytes(1, &p::message(&[p::uint(1, 0)]).unwrap()),
        p::bytes(2, b"wxabcdef0123456789"),
        p::bytes(3, b"pages/bill/index?a=1"),
        p::bytes(7, b"pages/bill/index"),
        p::bytes(8, &lite),
        p::bytes(9, &err_info),
    ])
    .unwrap();
    let biz_res = crate::protocol::decode_launch_business_wxaapp_response(&biz_resp).unwrap();
    assert_eq!(biz_res.app_id, "wxabcdef0123456789");
    assert_eq!(biz_res.path_and_query, "pages/bill/index?a=1");
    assert_eq!(biz_res.lite_app_id.as_deref(), Some("wxalite_bill"));
    assert_eq!(biz_res.lite_app_page.as_deref(), Some("pages/detail/index"));
    assert_eq!(biz_res.errcode, 0);
}

#[test]
fn launch_context_parses_short_links_and_mp_urls() {
    let sl = crate::MiniProgramLaunchContext::from_url_or_short_link(
        "#小程序://示例/XYZ",
        Some("wxid_1"),
    )
    .unwrap();
    assert_eq!(sl.short_link.as_deref(), Some("#小程序://示例/XYZ"));
    assert_eq!(sl.account_username.as_deref(), Some("wxid_1"));

    let mp = crate::MiniProgramLaunchContext::from_url_or_short_link(
        "https://mp.weixin.qq.com/a/?appid=wx123456&path=pages%2Fdetail%2Findex%3Fid%3D7&scene=1011",
        None,
    )
    .unwrap();
    assert_eq!(mp.app_id, "wx123456");
    assert_eq!(mp.scene, crate::scene::QR_SCAN);
    assert_eq!(mp.query.get("id").map(String::as_str), Some("7"));
}

#[test]
fn disk_cache_clear_app_and_clear_all_and_zstd_error() {
    let dir = std::env::temp_dir().join(format!("wx_cache_test_{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    let cache = crate::MiniProgramDiskCache::new(&dir);
    cache
        .save_package_bytes("wx_a", 1, None, b"123456")
        .unwrap();
    cache
        .save_package_bytes("wx_b", 2, None, b"abcdef")
        .unwrap();
    assert!(cache.total_size_bytes() >= 12);

    cache.clear_app("wx_a").unwrap();
    assert!(cache.load_package_bytes("wx_a", 1, None, None).is_none());
    assert!(cache.load_package_bytes("wx_b", 2, None, None).is_some());

    cache.clear_all().unwrap();
    assert_eq!(cache.total_size_bytes(), 0);
    let _ = std::fs::remove_dir_all(&dir);

    let err =
        crate::crypto::decrypt_wxapkg_if_needed(b"\x28\xB5\x2F\xFD\x00\x00", "wx_a").unwrap_err();
    assert!(err.to_string().contains("Zstd-compressed"));
}

#[test]
fn app_config_parses_preload_rule_independent_and_disable_swipe_back() {
    let raw = br#"{
        "entryPagePath": "pages/index/index.html",
        "lazyCodeLoading": "requiredComponents",
        "window": { "disableSwipeBack": true, "homeButton": false },
        "subPackages": [{ "root": "pkgA", "independent": true, "pages": ["pages/a"] }],
        "preloadRule": { "pages/index/index": { "network": "all", "packages": ["pkgA"] } }
    }"#;
    let cfg: crate::AppConfig = serde_json::from_slice(raw).unwrap();
    assert_eq!(cfg.lazy_code_loading.as_deref(), Some("requiredComponents"));
    assert_eq!(
        cfg.window.as_ref().and_then(|w| w.disable_swipe_back),
        Some(true)
    );
    assert_eq!(cfg.window.as_ref().and_then(|w| w.home_button), Some(false));
    assert_eq!(cfg.sub_packages[0].independent, Some(true));
    assert!(cfg.preload_rule.contains_key("pages/index/index"));
}

#[test]
fn app_config_parses_object_renderer_and_resilient_fallback() {
    let raw = br#"{
        "entryPagePath": "pages/index/index.html",
        "pages": ["pages/index/index", "pages/me/me"],
        "renderer": { "allUsed": ["webview"], "default": "webview" },
        "tabBar": { "custom": true, "list": [{ "pagePath": "pages/index/index", "text": "Home" }] },
        "subPackages": [{ "root": "pkgA", "pages": ["a"] }],
        "futureField": { "nested": 42 }
    }"#;
    let cfg = crate::wxapkg::parse_app_config(raw);
    assert_eq!(
        cfg.entry_page_path.as_deref(),
        Some("pages/index/index.html")
    );
    assert_eq!(cfg.pages, vec!["pages/index/index", "pages/me/me"]);
    assert_eq!(cfg.tab_bar.as_ref().and_then(|t| t.custom), Some(true));
    assert_eq!(cfg.sub_packages.len(), 1);
    assert!(cfg.renderer.as_ref().is_some_and(|v| v.is_object()));
    assert_eq!(
        cfg.extra.get("futureField"),
        Some(&serde_json::json!({ "nested": 42 }))
    );

    // Even if one typed field has an unexpected JSON type, resilient fallback preserves tabBar/pages.
    let bad_field = br#"{
        "entryPagePath": "pages/home/home.html",
        "pages": ["pages/home/home"],
        "resizable": "not-a-bool",
        "tabBar": { "custom": true, "list": [{ "pagePath": "pages/home/home", "text": "Home" }] }
    }"#;
    let cfg2 = crate::wxapkg::parse_app_config(bad_field);
    assert_eq!(
        cfg2.entry_page_path.as_deref(),
        Some("pages/home/home.html")
    );
    assert_eq!(cfg2.pages, vec!["pages/home/home"]);
    assert_eq!(cfg2.tab_bar.as_ref().and_then(|t| t.custom), Some(true));
}

#[test]
fn cookie_jar_scopes_by_domain_and_deletes_on_max_age_zero() {
    let app_id = "wx_cookie_domain_test";
    crate::store_session_cookies(
        app_id,
        "api.example.com",
        &[
            "sid=abc123; Path=/; Domain=.example.com".to_string(),
            "hostonly=h1; Path=/".to_string(),
            "evil=nope; Domain=other.com".to_string(),
        ],
    );
    let hdr_sub = crate::session_cookie_header(app_id, "sub.example.com").unwrap();
    assert!(hdr_sub.contains("sid=abc123"));
    assert!(!hdr_sub.contains("hostonly=h1"));
    assert!(!hdr_sub.contains("evil=nope"));

    let hdr_api = crate::session_cookie_header(app_id, "api.example.com").unwrap();
    assert!(hdr_api.contains("sid=abc123"));
    assert!(hdr_api.contains("hostonly=h1"));
    assert!(crate::session_cookie_header(app_id, "other.com").is_none());

    crate::store_session_cookies(
        app_id,
        "api.example.com",
        &["sid=deleted; Domain=.example.com; Max-Age=0".to_string()],
    );
    assert!(crate::session_cookie_header(app_id, "sub.example.com").is_none());
    let hdr_api_after = crate::session_cookie_header(app_id, "api.example.com").unwrap();
    assert_eq!(hdr_api_after, "hostonly=h1");
}

#[test]
fn cookie_jar_enforces_entry_size_per_bucket_cap_and_lru_bucket_eviction() {
    let oversized_val = "x".repeat(crate::MAX_COOKIE_ENTRY_BYTES + 16);
    crate::store_session_cookies(
        "wx_cookie_cap_app",
        "cap-host",
        &[
            format!("huge={oversized_val}; Path=/"),
            "small=ok; Path=/".to_string(),
        ],
    );
    assert_eq!(
        crate::session_cookie_header("wx_cookie_cap_app", "cap-host").as_deref(),
        Some("small=ok")
    );

    let many_cookies: Vec<String> = (0..(crate::MAX_COOKIES_PER_BUCKET + 10))
        .map(|i| format!("k{i:03}=v{i}; Path=/"))
        .collect();
    crate::store_session_cookies("wx_cookie_cap_app", "many-host", &many_cookies);
    let many_hdr = crate::session_cookie_header("wx_cookie_cap_app", "many-host").unwrap();
    assert_eq!(
        many_hdr.split("; ").count(),
        crate::MAX_COOKIES_PER_BUCKET
    );

    crate::store_session_cookies(
        "wx_hot_bucket",
        "hot-host",
        &["token=keep_alive; Path=/".to_string()],
    );
    for idx in 0..(crate::MAX_COOKIE_BUCKETS + 4) {
        let _ = crate::session_cookie_header("wx_hot_bucket", "hot-host");
        crate::store_session_cookies(
            &format!("wx_ephemeral_{idx}"),
            "ephemeral-host",
            &["c=1; Path=/".to_string()],
        );
    }
    assert_eq!(
        crate::session_cookie_header("wx_hot_bucket", "hot-host").as_deref(),
        Some("token=keep_alive")
    );
    assert!(
        crate::APP_COOKIE_JAR.lock().unwrap().buckets.len() <= crate::MAX_COOKIE_BUCKETS
    );
}

#[test]
fn disk_cache_enforces_lru_byte_and_app_count_limits() {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_nanos();
    let root = std::env::temp_dir().join(format!("wx_mp_lru_limits_{nanos}"));
    let cache = crate::MiniProgramDiskCache::with_limits(&root, 2500, 2, 3);

    cache
        .save_package_bytes("wx_app_1", 1, None, &[b'a'; 1000])
        .unwrap();
    std::thread::sleep(std::time::Duration::from_millis(15));
    cache
        .save_package_bytes("wx_app_2", 1, None, &[b'b'; 1000])
        .unwrap();
    std::thread::sleep(std::time::Duration::from_millis(15));
    assert!(cache.load_package_bytes("wx_app_1", 1, None, None).is_some());
    std::thread::sleep(std::time::Duration::from_millis(15));
    cache
        .save_package_bytes("wx_app_3", 1, None, &[b'c'; 1000])
        .unwrap();

    assert!(
        cache.load_package_bytes("wx_app_2", 1, None, None).is_none(),
        "LRU app wx_app_2 should be evicted when app/byte cap is exceeded"
    );
    assert!(cache.load_package_bytes("wx_app_1", 1, None, None).is_some());
    assert!(cache.load_package_bytes("wx_app_3", 1, None, None).is_some());
    assert!(cache.total_size_bytes() <= 2500);

    for idx in 0..5 {
        let meta = crate::MiniProgramMetadata {
            app_id: format!("wx_attr_{idx}"),
            nickname: format!("App {idx}"),
            app_version: 1,
            ..Default::default()
        };
        cache.save_attr(&meta).unwrap();
        std::thread::sleep(std::time::Duration::from_millis(10));
    }
    let attr_count = std::fs::read_dir(root.join("attrs"))
        .unwrap()
        .flatten()
        .count();
    assert!(attr_count <= 3, "expected <= 3 attr files, got {attr_count}");
    let _ = std::fs::remove_dir_all(&root);
}

#[test]
fn boot_html_base_css_and_irc_hydration_guards() {
    let raw = crate::MiniProgramPackage::build_plain_wxapkg(&[
        (
            "/app-config.json",
            br#"{"entryPagePath":"pages/index/home","pages":["pages/index/home"]}"#,
        ),
        ("/app-service.js", b"Page({});"),
    ])
    .unwrap();
    let pkg = crate::MiniProgramPackage::from_plain_wxapkg(&raw, "wx_test_irc").unwrap();
    let launch = crate::MiniProgramLaunchContext::default();
    let html = crate::runtime::build_boot_html(&pkg, &launch);

    // wx-input must not be forced into border-box, matching WeChat default content-box sizing.
    assert!(
        !html.contains("wx-input, wx-button"),
        "wx-input should use content-box by default"
    );
    assert!(html.contains("wx-button, wx-textarea"));

    // Unlayered disabled button defaults must appear after `@layer wx-base` closes so page WXSS overrides cleanly.
    let disabled_rule = "wx-button[disabled]:where(:not([type]):not([plain]))";
    let disabled_pos = html.find(disabled_rule).expect("disabled rule present");
    let base_layer_start = html.find("@layer wx-base {").expect("wx-base layer start");
    assert!(disabled_pos > base_layer_start);
    let before_disabled = &html[base_layer_start..disabled_pos];
    assert!(before_disabled.contains("\n}\n"));

    // Inline IRC hydration script must appear before app-service.js and forward navigationStyle in firstPaint.
    let irc_pos = html.find("wx_irc:").expect("inline irc script present");
    let service_pos = html
        .find("./app-service.js")
        .expect("app-service.js script tag present");
    assert!(irc_pos < service_pos);
    assert!(html.contains("navigationStyle: navStyle"));
    assert!(html.contains("method: 'firstPaint'"));
}

#[test]
fn runtime_js_contains_systemic_gif_irc_and_observer_fixes() {
    let js = crate::runtime::RUNTIME_JS;
    assert!(js.contains("rebindPageIntersectionObservers"));
    assert!(js.contains("maybeProxyRemoteGifUrl"));
    assert!(js.contains("setInitialRenderingCache"));
    assert!(js.contains("getInitialRenderingCacheMode"));
    assert!(js.contains("isMeaningfulRenderedTree"));
}

#[test]
fn runtime_js_propagates_slot_ancestors_and_component_relations() {
    let js = crate::runtime::RUNTIME_JS;
    assert!(js.contains("ancestors: nextAncestors"));
    assert!(!js.contains("ancestors: compAncestors || []"));
    assert!(js.contains("sortRelationList"));
    assert!(js.contains("matchRelationEntry"));
    assert!(js.contains("flattenSlotChildren"));
    assert!(js.contains("finalizeRenderRelationChanges"));
}

#[test]
fn runtime_supports_async_require_plugin_and_webview_overlay() {
    let js = crate::runtime::RUNTIME_JS;
    assert!(js.contains("pluginSubPackageMap"));
    assert!(js.contains("failedPluginSubPackages"));
    assert!(js.contains("global.requirePlugin.async"));
    assert!(js.contains("syncNativeWebViewOverlay"));
    assert!(js.contains("global.__wxNativeWebViewEvent"));
    assert!(js.contains("sendToHost('webViewSync'"));

    let html = crate::runtime::build_boot_html(
        &crate::MiniProgramPackage {
            app_id: "wxwv".into(),
            files: Default::default(),
            config: Default::default(),
        },
        &crate::MiniProgramLaunchContext::default(),
    );
    assert!(html.contains("iframe.wx-web-view, wx-web-view"));
}

#[test]
fn public_lib_v3_17_5_assets_decompress_cleanly() {
    let required = [
        "WAServiceMainContext.js",
        "WASubContext.js",
        "WAWebview.js",
        "WAWorker.js",
        "WAWorkerSubContext.js",
        "WAPageFrame.html",
        "version.json",
    ];
    for name in required {
        let (mime, bytes) = crate::read_public_lib_file(name)
            .unwrap_or_else(|| panic!("missing publicLib asset {name}"));
        assert!(!bytes.is_empty(), "empty asset {name}");
        assert!(!mime.is_empty());
        let (mime2, bytes2) = crate::read_public_lib_file(&format!("/__publiclib__/{name}"))
            .unwrap_or_else(|| panic!("missing prefixed asset {name}"));
        assert_eq!(mime, mime2);
        assert_eq!(bytes.len(), bytes2.len());
    }
    let (_, ver_bytes) = crate::read_public_lib_file("version.json").unwrap();
    let ver_str = String::from_utf8(ver_bytes).unwrap();
    assert!(ver_str.contains("3.17.5"));
}

#[test]
fn official_wx_config_and_dual_page_scripts_handle_lazy_subpkg_and_plugins() {
    let mut files = std::collections::BTreeMap::new();
    files.insert(
        "/app-config.json".to_string(),
        br#"{
            "entryPagePath": "pages/index/home.html",
            "pages": ["pages/index/home", "pages/sub/detail"],
            "lazyCodeLoading": "requiredComponents",
            "subPackages": [{"root": "pages/sub/", "independent": false}],
            "window": {"navigationBarTitleText": "TestApp"}
        }"#
        .to_vec(),
    );
    files.insert("/app-wxss.js".to_string(), b"/* wxss */".to_vec());
    files.insert("/common.app.js".to_string(), b"/* common */".to_vec());
    files.insert("/webview.app.js".to_string(), b"/* webview */".to_vec());
    files.insert(
        "/pages/sub/app-wxss.js".to_string(),
        b"/* sub wxss */".to_vec(),
    );
    files.insert(
        "/pages/sub/webview.app.js".to_string(),
        b"/* sub wv */".to_vec(),
    );
    files.insert(
        "/__plugins__/wxplug123/appservice.js".to_string(),
        b"/* plug svc */".to_vec(),
    );

    let cfg = crate::wxapkg::parse_app_config(files.get("/app-config.json").unwrap());
    let pkg = crate::MiniProgramPackage {
        app_id: "wxtestdual".to_string(),
        files,
        config: cfg,
    };
    let launch = crate::MiniProgramLaunchContext {
        app_id: "wxtestdual".to_string(),
        scene: 1001,
        ..Default::default()
    };
    let wx_cfg = crate::build_official_wx_config_json(&pkg, &launch, None);
    assert_eq!(wx_cfg["isIsolateContext"], serde_json::json!(true));
    assert_eq!(wx_cfg["isLazyLoad"], serde_json::json!(true));
    assert_eq!(wx_cfg["renderer"], serde_json::json!("webview"));
    assert_eq!(wx_cfg["SDKVersion"], serde_json::json!("3.17.5"));
    assert_eq!(
        wx_cfg["global"]["window"]["navigationBarTitleText"],
        serde_json::json!("TestApp")
    );
    let plugs = wx_cfg["separatedPlugins"].as_array().unwrap();
    assert_eq!(plugs.len(), 1);
    assert_eq!(plugs[0]["plugin_id"], serde_json::json!("wxplug123"));

    let plan = crate::collect_dual_page_scripts(&pkg, "pages/sub/detail");
    let scripts = plan["scripts"].as_array().unwrap();
    let list: Vec<&str> = scripts.iter().filter_map(|v| v.as_str()).collect();
    assert!(list.contains(&"/app-wxss.js"));
    assert!(list.contains(&"/common.app.js"));
    assert!(list.contains(&"/webview.app.js"));
    assert!(list.contains(&"/pages/sub/app-wxss.js"));
    assert!(list.contains(&"/pages/sub/webview.app.js"));

    let host = crate::MiniProgramVirtualHost {
        package: &pkg,
        launch: &launch,
        metadata: None,
    };
    assert!(host
        .read_asset("/pages/sub/__plugins__/wxplug123/appservice.js")
        .is_some());
    assert!(host.read_asset("/__publiclib__/WAWebview.js").is_some());
    assert!(host.read_asset("/__dual__/wx_config.json").is_some());
}

#[test]
fn h5auth_ext_transfer_websearch_codecs_and_json_parser() {
    use wechat_protocol::{protobuf as p, AccountState};

    let acct = AccountState {
        schema: 1,
        device: wechat_protocol::DeviceProfile {
            device_id: vec![b'S'; 16],
            device_type: "synthetic-device".into(),
            client_version: -227271398,
        },
        uin: 99999,
        own_username: "wxid_synthetic".into(),
        cookie: vec![],
        session_key: vec![7; 16],
        request_key: vec![8; 24],
        response_key: vec![9; 24],
        auto_auth_key: vec![],
        key_info: vec![],
        database_password: vec![],
        auth_snapshot: wechat_protocol::AuthSnapshot::default(),
        long_host: "long.weixin.qq.com".into(),
        short_host: "szshort.weixin.qq.com".into(),
    };

    let opt_uint = |fields: &[p::Field], num: u32| -> Option<u64> {
        fields.iter().find_map(|f| {
            if f.number == num {
                if let p::Value::Varint(v) = f.value {
                    return Some(v);
                }
            }
            None
        })
    };

    // 1. H5AuthRequest: field 2 == 0xe100_1000
    let h5_req = crate::protocol::encode_h5_auth_request(&acct).expect("encode_h5_auth_request");
    let h5_fields = p::decode(&h5_req).unwrap();
    assert!(p::optional_data(&h5_fields, 1).unwrap().is_some());
    assert_eq!(
        opt_uint(&h5_fields, 2),
        Some(crate::protocol::H5_AUTH_CONTEXT)
    );
    assert!(p::optional_data(&h5_fields, 6).unwrap().is_none());

    // 2. H5AuthResponse decoding + dynamic route resolution (nested or direct field 5; field 6 = 0 disables)
    let route_entry = p::message(&[
        p::bytes(1, b"wxSearchWeappRec"),
        p::uint(2, 6674),
        p::bytes(3, b"/cgi-bin/micromsg-bin/transfer/searchh5exttransfer"),
    ])
    .unwrap();
    let route_list = p::message(&[p::uint(1, 1), p::bytes(2, &route_entry)]).unwrap();
    let h5_resp = p::message(&[
        p::bytes(1, &p::message(&[p::uint(1, 0)]).unwrap()),
        p::bytes(2, b"tok_synth"),
        p::uint(3, 3600),
        p::bytes(4, b"pk_tok"),
        p::bytes(5, &route_list),
        p::uint(6, 1),
    ])
    .unwrap();
    let session = crate::protocol::decode_h5_auth_response(&h5_resp, 1000).unwrap();
    assert!(session.enable_dynamic_routing);
    assert!(session.is_valid(1500));
    assert!(!session.is_valid(4590));
    assert_eq!(
        session.resolve_route("wxSearchWeappRec"),
        (
            6674,
            "/cgi-bin/micromsg-bin/transfer/searchh5exttransfer".to_string()
        )
    );
    assert_eq!(
        session.resolve_route("otherScope"),
        (
            crate::CGI_H5_EXT_TRANSFER,
            "/cgi-bin/micromsg-bin/transfer/h5exttransfer".to_string()
        )
    );

    let h5_resp_direct = p::message(&[
        p::bytes(1, &p::message(&[p::uint(1, 0)]).unwrap()),
        p::bytes(2, b"tok_synth"),
        p::uint(3, 3600),
        p::bytes(4, b"pk_tok"),
        p::bytes(5, &route_entry),
    ])
    .unwrap();
    let session_direct = crate::protocol::decode_h5_auth_response(&h5_resp_direct, 1000).unwrap();
    assert!(session_direct.enable_dynamic_routing);
    assert_eq!(
        session_direct.resolve_route("wxSearchWeappRec"),
        (
            6674,
            "/cgi-bin/micromsg-bin/transfer/searchh5exttransfer".to_string()
        )
    );

    let h5_resp_disabled = p::message(&[
        p::bytes(1, &p::message(&[p::uint(1, 0)]).unwrap()),
        p::bytes(2, b"tok_synth"),
        p::uint(3, 3600),
        p::bytes(4, b"pk_tok"),
        p::bytes(5, &route_list),
        p::uint(6, 0),
    ])
    .unwrap();
    let session_disabled =
        crate::protocol::decode_h5_auth_response(&h5_resp_disabled, 1000).unwrap();
    assert!(!session_disabled.enable_dynamic_routing);
    assert_eq!(
        session_disabled.resolve_route("wxSearchWeappRec"),
        (
            crate::CGI_H5_EXT_TRANSFER,
            "/cgi-bin/micromsg-bin/transfer/h5exttransfer".to_string()
        )
    );

    // 3. H5ExtTransferRequest / H5ExtTransferResponse (field 5 omitted; BaseRequest JSON injection)
    let transfer_req = crate::protocol::encode_h5_ext_transfer_request(
        &acct,
        "tok_synth",
        "wxSearchWeappRec",
        u32::from(crate::CGI_ACCOUNT_WEB_SEARCH),
        crate::PATH_ACCOUNT_WEB_SEARCH,
        r#"{"Keyword":"coffee"}"#,
    )
    .unwrap();
    let tf = p::decode(&transfer_req).unwrap();
    assert_eq!(
        p::optional_data(&tf, 3).unwrap(),
        Some(b"tok_synth".as_slice())
    );
    assert_eq!(
        p::optional_data(&tf, 5).unwrap(),
        Some(crate::protocol::H5_SEARCH_URL.as_bytes())
    );
    assert_eq!(
        p::optional_data(&tf, 7).unwrap(),
        Some(b"wxSearchWeappRec".as_slice())
    );
    let jsapi_req = p::decode(p::optional_data(&tf, 2).unwrap().unwrap()).unwrap();
    assert_eq!(
        p::optional_data(&jsapi_req, 1).unwrap(),
        Some(crate::PATH_ACCOUNT_WEB_SEARCH.as_bytes())
    );
    assert_eq!(
        opt_uint(&jsapi_req, 3),
        Some(u64::from(crate::CGI_ACCOUNT_WEB_SEARCH))
    );
    assert_eq!(opt_uint(&jsapi_req, 5), None);

    let transfer_req_injected = crate::protocol::encode_h5_ext_transfer_request_with_profile(
        &acct,
        "tok_synth",
        "wxSearchWeappRec",
        u32::from(crate::CGI_ACCOUNT_WEB_SEARCH),
        crate::PATH_ACCOUNT_WEB_SEARCH,
        r#"{"Keyword":"coffee"}"#,
        &crate::DownloadRequestProfile::default(),
        true,
        crate::protocol::H5_TRANSFER_CONTROL_DEFAULT,
    )
    .unwrap();
    let tf_inj = p::decode(&transfer_req_injected).unwrap();
    assert_eq!(opt_uint(&tf_inj, 6), Some(400));
    let jsapi_inj = p::decode(p::optional_data(&tf_inj, 2).unwrap().unwrap()).unwrap();
    let req_json_val: serde_json::Value =
        serde_json::from_slice(p::optional_data(&jsapi_inj, 2).unwrap().unwrap()).unwrap();
    assert_eq!(req_json_val["Keyword"], "coffee");
    assert_eq!(req_json_val["BaseRequest"]["Uin"], 99999);
    assert_eq!(req_json_val["BaseRequest"]["ClientVersion"], -227271398);
    assert_eq!(req_json_val["BaseRequest"]["DeviceID"], "SSSSSSSSSSSSSSSS");
    assert_eq!(req_json_val["BaseRequest"]["DeviceType"], "");
    assert_eq!(req_json_val["BaseRequest"]["Scene"], 0);
    assert!(req_json_val["BaseRequest"]["SessionKey"].is_string());

    let pc_json: serde_json::Value =
        serde_json::from_str(&crate::protocol::build_wxa_pc_search_json(
            "novel",
            0,
            crate::WXA_SEARCH_SCENE_S1S_VERTICAL,
            "sid_pc",
            "sess_pc",
        ))
        .unwrap();
    assert_eq!(pc_json["Keyword"], "novel");
    assert_eq!(pc_json["IsHomePage"], 0);
    assert_eq!(pc_json["BusinessType"], "262208");
    assert_eq!(pc_json["Scene"], crate::WXA_SEARCH_SCENE_S1S_VERTICAL);
    assert_eq!(pc_json["Offset"], 0);
    assert_eq!(pc_json["DisplayPattern"], 2);
    assert_eq!(pc_json["Language"], "zh_CN");
    assert_eq!(pc_json["SessionID"], "sess_pc");
    assert_eq!(pc_json["SearchID"], "sid_pc");
    assert_eq!(
        pc_json["CliVersion"],
        crate::protocol::WXA_SEARCH_CLI_VERSION
    );

    let jsapi_resp = p::message(&[
        p::uint(1, 0),
        p::bytes(2, b"ok"),
        p::bytes(3, br#"{"Json":"{\"searchID\":\"s1\",\"data\":[]}"}"#),
    ])
    .unwrap();
    let transfer_resp = p::message(&[
        p::bytes(1, &p::message(&[p::uint(1, 0)]).unwrap()),
        p::bytes(2, &jsapi_resp),
    ])
    .unwrap();
    let decoded_transfer =
        crate::protocol::decode_h5_ext_transfer_response(&transfer_resp).unwrap();
    assert_eq!(decoded_transfer.ret, 0);
    assert!(decoded_transfer.resp_json.contains("searchID"));

    // 4. WebSearchRequest / WebSearchResponse
    let ws_req = crate::protocol::encode_web_search_request(
        &acct,
        "coffee",
        10,
        crate::WXA_SEARCH_BUSINESS_TYPE,
        crate::WXA_SEARCH_SCENE_WXAPP,
        "sid_1",
        "sess_1",
    )
    .unwrap();
    let wsf = p::decode(&ws_req).unwrap();
    assert_eq!(opt_uint(&wsf, 4), Some(262208));
    assert_eq!(opt_uint(&wsf, 5), Some(80214302));
    assert_eq!(opt_uint(&wsf, 8), Some(201));

    let ws_resp = p::message(&[
        p::bytes(1, &p::message(&[p::uint(1, 0)]).unwrap()),
        p::uint(3, 20),
        p::bytes(4, br#"{"searchID":"s2","data":[]}"#),
        p::uint(5, 1),
    ])
    .unwrap();
    let (off, json_str, has_more) = crate::protocol::decode_web_search_response(&ws_resp).unwrap();
    assert_eq!(off, 20);
    assert!(has_more);
    assert!(json_str.contains("s2"));

    // 5. parse_miniprogram_search_json: double-encoded envelope, highlight tags, dedup, filtering
    let inner_payload = serde_json::json!({
        "searchID": "search_99",
        "offset": 10,
        "continueFlag": 1,
        "data": [
            {
                "real_type": 262208,
                "items": [
                    {
                        "nickName": "<em class=\"highlight\">Luckin</em> Coffee &amp; Tea",
                        "desc": "Order <em>coffee</em> online",
                        "headImgUrl": "https://cdn.example.com/a.png",
                        "appVersion": 42,
                        "jumpInfo": {
                            "jumpType": 2,
                            "appId": "wx21c7506e98a2fe75",
                            "userName": "gh_luckin@app",
                            "relativeURL": "pages/index/index"
                        }
                    },
                    {
                        // duplicate of same appId should be deduplicated
                        "appID": "wx21c7506e98a2fe75",
                        "userName": "gh_luckin@app",
                        "nickName": "Duplicate"
                    },
                    {
                        "appId": "wx9999999999999999",
                        "userName": "gh_other@app",
                        "nickName": "OtherApp"
                    }
                ]
            },
            {
                // non-Mini-Program article box should be ignored
                "real_type": 2,
                "items": [
                    {
                        "title": "Random Article",
                        "jumpUrl": "https://mp.weixin.qq.com/s/123"
                    }
                ]
            }
        ]
    });
    let outer_envelope = serde_json::json!({ "Json": inner_payload.to_string() }).to_string();
    let parsed = crate::protocol::parse_miniprogram_search_json(&outer_envelope, 0);
    assert_eq!(parsed.search_id, "search_99");
    assert_eq!(parsed.next_offset, 10);
    assert!(parsed.has_more);
    assert_eq!(parsed.items.len(), 2);
    assert_eq!(parsed.items[0].nickname, "Luckin Coffee & Tea");
    assert_eq!(parsed.items[0].description, "Order coffee online");
    assert_eq!(parsed.items[0].app_id, "wx21c7506e98a2fe75");
    assert_eq!(parsed.items[0].username, "gh_luckin@app");
    assert_eq!(parsed.items[0].page_path, "pages/index/index");
    assert_eq!(parsed.items[0].app_version, 42);
    assert_eq!(parsed.items[1].app_id, "wx9999999999999999");

    // 6. subBoxes + boxExtInfo.real_type=262208 + gh_ without @app + UnifiedAccount source object
    let subbox_payload = serde_json::json!({
        "searchID": "search_sub_1",
        "offset": 0,
        "continueFlag": 0,
        "data": [
            {
                "subBoxes": [
                    {
                        "boxExtInfo": { "real_type": 262208 },
                        "items": [
                            {
                                "title": "<em class=\"highlight\">番茄</em>免费小说",
                                "desc": "海量小说免费看",
                                "thumbUrl": "https://cdn.example.com/fanqie.png",
                                "userName": "gh_abcdef123456",
                                "source": {
                                    "title": "字节跳动",
                                    "iconUrl": "https://cdn.example.com/src.png"
                                },
                                "jumpInfo": {
                                    "jumpType": 2,
                                    "userName": "gh_abcdef123456",
                                    "weappUrl": "pages/home/home"
                                }
                            }
                        ]
                    },
                    {
                        // Pure BIZ Official Account must NOT be treated as Mini Program
                        "boxExtInfo": { "real_type": 1 },
                        "items": [
                            {
                                "title": "某公众号",
                                "userName": "gh_bizonly999",
                                "jumpInfo": { "jumpType": 1 }
                            }
                        ]
                    }
                ]
            }
        ]
    });
    let subbox_env = serde_json::json!({ "Json": subbox_payload.to_string() }).to_string();
    let sub_parsed = crate::protocol::parse_miniprogram_search_json(&subbox_env, 0);
    assert_eq!(sub_parsed.items.len(), 1);
    assert_eq!(sub_parsed.items[0].username, "gh_abcdef123456@app");
    assert_eq!(sub_parsed.items[0].nickname, "番茄免费小说");
    assert_eq!(
        sub_parsed.items[0].icon_url,
        "https://cdn.example.com/fanqie.png"
    );
    assert_eq!(sub_parsed.items[0].source_tag, "字节跳动");
    assert_eq!(sub_parsed.items[0].page_path, "pages/home/home");

    // 7. inspect_search_json_error
    assert_eq!(
        crate::protocol::inspect_search_json_error(r#"{"ret":0,"data":[]}"#),
        None
    );
    assert_eq!(
        crate::protocol::inspect_search_json_error(&subbox_env),
        None
    );
    assert_eq!(
        crate::protocol::inspect_search_json_error(
            r#"{"BaseResponse":{"Ret":-1,"ErrMsg":{"String":"invalid"}}}"#
        ),
        Some((-1, "invalid".to_string()))
    );
    assert_eq!(
        crate::protocol::inspect_search_json_error(
            r#"{"Json":"{\"ret\":1001,\"errmsg\":\"freq limit\"}"}"#
        ),
        Some((1001, "freq limit".to_string()))
    );
}

#[test]
fn wxaruntime_payment_codecs_and_parsers() {
    for invalid in [
        "<html>error: wx.errcode=405;</html>",
        "wx.errcode=405oops;",
        "wx.errcode=403;wx.errcode=405;",
        r#"{"retCode":405,"errcode":403}"#,
        r#"{"retCode":"405"}"#,
    ] {
        assert_eq!(crate::parse_wxaruntime_qrconnect_body(invalid), (-1, None));
    }
    let account = sample_account();
    let req =
        crate::protocol::encode_get_runtime_session_request(&account, crate::WXA_RUNTIME_APP_ID)
            .expect("encode getruntimesession");
    let decoded_req = p::decode(&req).expect("decode getruntimesession req");
    let req_fields: Vec<u32> = decoded_req.iter().map(|f| f.number).collect();
    assert_eq!(req_fields, vec![1, 2, 3]);
    assert!(req
        .windows(crate::WXA_RUNTIME_APP_ID.len())
        .any(|w| w == crate::WXA_RUNTIME_APP_ID.as_bytes()));
    assert_eq!(
        decoded_req
            .iter()
            .find(|f| f.number == 3)
            .and_then(|f| match f.value {
                p::Value::Varint(v) => Some(v),
                _ => None,
            }),
        Some(0)
    );

    let mac = crate::protocol::h5_mac_profile();
    let mac_req = crate::protocol::encode_get_runtime_session_request_with_profile(
        &account,
        crate::WXA_RUNTIME_APP_ID,
        &mac,
    )
    .expect("encode mac getruntimesession");
    let mac_fields: Vec<u32> = p::decode(&mac_req)
        .expect("decode mac req")
        .into_iter()
        .map(|f| f.number)
        .collect();
    assert_eq!(mac_fields, vec![1, 2, 3]);

    let base_ok = p::message(&[p::uint(1, 0)]).expect("base ok");
    let fake_resp = p::message(&[p::bytes(1, &base_ok), p::bytes(2, b"runtime_sess_abc123")])
        .expect("build resp");
    let sid = crate::protocol::decode_get_runtime_session_response(&fake_resp)
        .expect("decode getruntimesession resp");
    assert_eq!(sid, "runtime_sess_abc123");

    let body = crate::build_wxaruntime_getuuid_body(
        "wx1234567890abcdef",
        "runtime_sess_abc123",
        "requestPayment",
        &serde_json::json!({ "package": "prepay_id=wx999", "signType": "RSA" }),
    );
    assert_eq!(body["appid"], "wx1234567890abcdef");
    let req_data_str = body["req_data"]
        .as_str()
        .expect("req_data must be a JSON string");
    let req_data: serde_json::Value =
        serde_json::from_str(req_data_str).expect("req_data JSON parse");
    assert_eq!(req_data["rumtimeAppid"], crate::WXA_RUNTIME_APP_ID);
    assert_eq!(req_data["runtimeTicket"], "Test");
    assert_eq!(req_data["runtimeSessionId"], "runtime_sess_abc123");
    assert_eq!(req_data["pathType"], 1);
    let invoke_data_str = req_data["invokeData"]
        .as_str()
        .expect("invokeData must be a JSON string");
    let invoke_data: serde_json::Value =
        serde_json::from_str(invoke_data_str).expect("invokeData JSON parse");
    assert_eq!(invoke_data["miniprogramAppID"], "wx1234567890abcdef");
    assert_eq!(invoke_data["name"], "requestPayment");
    assert_eq!(invoke_data["isBridgedJsApi"], true);
    assert_eq!(invoke_data["transitiveData"], "");
    assert_eq!(invoke_data["jsapiType"], "appservice");
    let args_str = invoke_data["args"]
        .as_str()
        .expect("args must be a JSON string");
    assert!(args_str.contains("prepay_id=wx999"));

    assert_eq!(
        crate::parse_wxaruntime_qrconnect_body(r#"{"retCode":405,"transitiveData":"ok_tok"}"#),
        (405, Some("ok_tok".to_string()))
    );
    assert_eq!(
        crate::parse_wxaruntime_qrconnect_body(r#"{"retCode":404}"#),
        (404, None)
    );
    assert_eq!(
        crate::parse_wxaruntime_qrconnect_body("window.wx_errcode=403;"),
        (403, None)
    );
    assert_eq!(
        crate::parse_wxaruntime_qrconnect_body("wx.errcode=405;wx.transitiveData=\"td123\";"),
        (405, Some("td123".to_string()))
    );
}

#[test]
fn single_scope_from_public_lib_and_settings_is_unambiguous() {
    assert_eq!(
        authorization_scope(&json!({"scope":["scope.record"]})),
        Some("scope.record")
    );
    assert_eq!(
        authorization_scope(&json!({"scope":"scope.userLocation"})),
        Some("scope.userLocation")
    );
    for value in [
        json!([]),
        json!(["scope.camera", "scope.record"]),
        json!([false]),
        json!("scope."),
        json!("scope.user Location"),
        json!("userInfo"),
    ] {
        assert!(authorization_scope(&json!({"scope":value})).is_none());
    }
}

#[test]
fn nested_network_lists_override_flat_keys_and_revoke_explicitly() {
    let mut meta = MiniProgramMetadata::default();
    protocol::apply_attr_kv(
        &mut meta,
        "WxaAppInfo",
        r#"{"RequestDomain":["https://old.example"],"Network":{"RequestDomain":["https://api.example"],"BizDomain":["https://site.example"],"TcpDomain":["tcp://stream.example:9001"],"UdpDomain":["udp://local.example:9090"],"WsRequestDomain":["wss://chat.example"]}}"#,
    );
    assert_eq!(meta.biz_domains, ["https://site.example"]);
    assert_eq!(meta.ws_request_domains, ["wss://chat.example"]);
    assert_eq!(meta.tcp_domains, ["tcp://stream.example:9001"]);
    assert_eq!(meta.udp_domains, ["udp://local.example:9090"]);
    let allowed =
        |s: &str| permits_network_url(&url::Url::parse(s).unwrap(), &meta.request_domains);
    assert!(allowed("https://api.example:443/v1"));
    assert!(!allowed("https://api.example.invalid/"));
    assert!(!allowed("https://api.example:8443/"));
    assert!(!allowed("https://old.example/"));
    assert!(!allowed("http://api.example/"));
    protocol::apply_attr_kv(
        &mut meta,
        "WxaAppInfo",
        r#"{"Network":{"RequestDomain":[]}}"#,
    );
    assert!(meta.request_domains.is_empty());
    assert_eq!(meta.biz_domains, ["https://site.example"]);
}

#[test]
fn stable_pass_through_info_populates_open_url_domains_and_round_trips() {
    let kv = |key: &str, value: &str| {
        p::message(&[p::bytes(1, key.as_bytes()), p::bytes(2, value.as_bytes())]).unwrap()
    };
    let raw = p::message(&[
        p::bytes(1, &p::message(&[p::uint(1, 0)]).unwrap()),
        p::bytes(2, b"ver"),
        p::bytes(3, &kv("WxaAppVersionInfo", r#"{"AppVersion":12}"#)),
        p::bytes(
            3,
            &kv(
                "StablePassThroughInfo",
                r#"{"wxa_open_url_domain_list":["tenpay.wechatpay.cn","kf.qq.com","tenpay.wechatpay.cn"]}"#,
            ),
        ),
        p::bytes(5, b"wx0d87bfbf7254037a"),
    ])
    .unwrap();
    let meta = protocol::decode_wxa_attr_sync_response(&raw).unwrap();
    assert_eq!(
        meta.open_url_domains,
        vec!["tenpay.wechatpay.cn", "kf.qq.com"]
    );
    assert_eq!(
        meta.stable_pass_through_info_json.as_deref(),
        Some(r#"{"wxa_open_url_domain_list":["tenpay.wechatpay.cn","kf.qq.com","tenpay.wechatpay.cn"]}"#)
    );
    let round_trip: MiniProgramMetadata =
        serde_json::from_value(serde_json::to_value(&meta).unwrap()).unwrap();
    assert_eq!(round_trip.open_url_domains, meta.open_url_domains);
    assert_eq!(
        round_trip.stable_pass_through_info_json,
        meta.stable_pass_through_info_json
    );
}

#[test]
fn module_alias_renderer_and_plugin_paths_are_bound_to_manifest() {
    let config = wxapkg::parse_app_config(br#"{"renderer":"skyline","subPackages":[{"name":"catalog","root":"pages/catalog/"}],"page":{"pages/catalog/home.html":{"renderer":"skyline"}}}"#);
    let mut package = MiniProgramPackage {
        app_id: "wx_unit".into(),
        files: Default::default(),
        config,
    };
    assert_eq!(package.module_root("catalog"), Some("pages/catalog"));
    assert_eq!(
        package.module_root("/pages/catalog/"),
        Some("pages/catalog")
    );
    assert!(package.module_root("missing").is_none());
    assert!(!package.contains_module_code("pages/catalog"));
    package
        .files
        .insert("/pages/catalog/home.webview.js".into(), b"void 0;".to_vec());
    assert!(package.contains_module_code("pages/catalog"));
    let plan = collect_dual_page_scripts(&package, "pages/catalog/home");
    assert_eq!(plan["requestedRenderer"], "skyline");
    assert_eq!(plan["scripts"][0], "/pages/catalog/home.webview.js");
    let cfg = build_official_wx_config_json(&package, &MiniProgramLaunchContext::default(), None);
    assert_eq!(
        cfg["page"]["pages/catalog/home.html"]["renderer"],
        "webview"
    );
    let mut plugin = MiniProgramPackage {
        app_id: "wxplug".into(),
        files: Default::default(),
        config: Default::default(),
    };
    plugin
        .files
        .insert("/__plugin__/wxplug/page-frame.js".into(), vec![1]);
    plugin
        .files
        .insert("/__plugins__/wxother/page-frame.js".into(), vec![2]);
    package.merge_plugin("wxplug", plugin);
    assert!(package
        .get_file("/__plugins__/wxplug/page-frame.js")
        .is_some());
    assert!(package
        .get_file("/__plugins__/wxother/page-frame.js")
        .is_none());
}

#[tokio::test]
async fn live_identity_never_falls_back_to_demo_or_unverified_plugins() {
    let launch = MiniProgramLaunchContext {
        app_id: "wx0123456789abcdef".to_owned(),
        ..Default::default()
    };
    let mut meta = MiniProgramMetadata::default();
    for method in [
        "login",
        "checkSession",
        "getSetting",
        "authorize",
        "getUserProfile",
        "getUserInfo",
    ] {
        let result = invoke_stateless_bridge(&launch, &meta, None, method, &serde_json::json!({}))
            .await
            .unwrap();
        assert!(!result.ok, "{method}");
    }
    let plugin = serde_json::json!({"plugins":[{"provider":"wx_provider","inner_version":3}]});
    assert!(
        !invoke_stateless_bridge(&launch, &meta, None, "verifyPlugin", &plugin)
            .await
            .unwrap()
            .ok
    );
    meta.plugins.push(crate::protocol::WxaPluginInfo {
        provider: "wx_provider".into(),
        inner_version: 2,
        ..Default::default()
    });
    assert!(
        !invoke_stateless_bridge(&launch, &meta, None, "verifyPlugin", &plugin)
            .await
            .unwrap()
            .ok
    );
    meta.plugins[0].inner_version = 3;
    assert!(
        invoke_stateless_bridge(&launch, &meta, None, "verifyPlugin", &plugin)
            .await
            .unwrap()
            .ok
    );
    for raw in [
        r#"{}"#,
        r#"{"err_code":4,"userInfo":{"nickName":"bad"}}"#,
        r#"{"data":{"errcode":1,"userInfo":{"nickName":"bad"}}}"#,
        "invalid",
    ] {
        assert!(!crate::live_user_profile("getUserInfo", raw).ok);
    }
    let parsed = crate::live_user_profile(
        "getUserProfile",
        r#"{"err_code":0,"data":{"userInfo":{"nickName":"fixture"},"signature":"verified"}}"#,
    );
    assert!(parsed.ok);
    assert_eq!(parsed.result["userInfo"]["nickName"], "fixture");
    assert_eq!(parsed.result["signature"], "verified");
}

#[test]
fn renderer_mixed_view_layout_uses_current_route_fallback_only() {
    let config = wxapkg::parse_app_config(
        br#"{
        "pages":["pages/home","catalog/item","solo/root"],
        "global":{"window":{"renderer":"skyline"}},
        "page":{"catalog/item.html":{"window":{"renderer":"skyline","navigationStyle":"custom"}},
                "solo/root":{"renderer":"webview"}},
        "subPackages":[{"root":"catalog/"},{"root":"solo/","independent":true}]
    }"#,
    );
    let mut pkg = MiniProgramPackage {
        app_id: "wx_unit".into(),
        files: Default::default(),
        config,
    };
    for path in [
        "/pageframe.js",
        "/app-service.js",
        "/catalog/common.app.js",
        "/catalog/webview.app.js",
        "/catalog/item.webview.js",
        "/solo/webview.app.js",
        "/solo/chunk_1.webview.js",
        "/solo/chunk_0.webview.js",
        "/solo/chunk_0.appservice.js",
        "/solo/chunk_other/hidden.webview.js",
    ] {
        pkg.files.insert(path.into(), b"void 0;".to_vec());
    }
    pkg.files
        .insert("/catalog/item.html".into(), b"<html></html>".to_vec());
    let plan = collect_dual_page_scripts(&pkg, "/catalog/item.html?q=1");
    assert_eq!(plan["requestedRenderer"], "skyline");
    assert_eq!(
        plan["scripts"],
        json!([
            "/pageframe.js",
            "/catalog/common.app.js",
            "/catalog/webview.app.js",
            "/catalog/item.webview.js"
        ])
    );
    let solo = collect_dual_page_scripts(&pkg, "solo/root");
    assert_eq!(solo["requestedRenderer"], "webview");
    assert_eq!(
        solo["scripts"],
        json!([
            "/solo/webview.app.js",
            "/solo/chunk_0.webview.js",
            "/solo/chunk_1.webview.js"
        ])
    );
    let cfg = build_official_wx_config_json(&pkg, &MiniProgramLaunchContext::default(), None);
    assert_eq!(cfg["global"]["window"]["renderer"], "webview");
    assert_eq!(
        cfg["page"]["catalog/item.html"]["window"]["renderer"],
        "webview"
    );
    assert_eq!(
        cfg["page"]["catalog/item.html"]["window"]["navigationStyle"],
        "custom"
    );
    assert_eq!(
        collect_dual_page_scripts(&pkg, "pages/home")["requestedRenderer"],
        "skyline"
    );
    pkg.files
        .insert("/common.app.js".into(), b"var common=1".to_vec());
    pkg.files
        .insert("/webview.app.js".into(), b"var view=1".to_vec());
    let cfg = build_official_wx_config_json(&pkg, &MiniProgramLaunchContext::default(), None);
    assert_eq!(cfg["isLazyLoad"], false);
    pkg.files
        .insert("/appservice.app.js".into(), b"var split=1".to_vec());
    let cfg = build_official_wx_config_json(&pkg, &MiniProgramLaunchContext::default(), None);
    assert_eq!(cfg["isLazyLoad"], true);
}

#[test]
fn mini_game_plan_is_derived_from_the_main_package_not_an_app_id_or_config_hint() {
    let raw = MiniProgramPackage::build_plain_wxapkg(&[
        (
            "/app-config.json",
            br#"{"deviceOrientation":"portrait","gamePlugins":{}}"#,
        ),
        ("/game.js", b"require('./lib/init')"),
        ("/lib/init.js", b"module.exports=1"),
        ("/project.private.config.json", b"{}"),
        ("/__dual__/ignore.js", b"void 0;"),
    ])
    .unwrap();
    let pkg = MiniProgramPackage::from_plain_wxapkg(&raw, "wx_unit").unwrap();
    let launch = MiniProgramLaunchContext::default();
    let host = MiniProgramVirtualHost {
        package: &pkg,
        launch: &launch,
        metadata: None,
    };
    let (_, bytes) = host.read_asset("/__dual__/wx_config.json").unwrap();
    let cfg: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
    let plan = &cfg["__ltMiniGame"];
    assert_eq!(plan["entry"], "/game.js");
    assert_eq!(plan["bytes"], pkg.get_file("/game.js").unwrap().len());
    assert_eq!(plan["modules"].as_array().unwrap().len(), 1);
    assert_eq!(plan["modules"][0]["path"], "/lib/init.js");
    assert_eq!(plan["orientation"], "portrait");
    assert!(!String::from_utf8(bytes).unwrap().contains("module.exports"));

    let raw = MiniProgramPackage::build_plain_wxapkg(&[
        ("/game.json", br#"{"deviceOrientation":"landscape"}"#),
        ("/game.js", b"wx.createCanvas()"),
    ])
    .unwrap();
    let pkg = MiniProgramPackage::from_plain_wxapkg(&raw, "other").unwrap();
    let cfg = build_official_wx_config_json(&pkg, &launch, None);
    assert_eq!(cfg["__ltMiniGame"]["orientation"], "landscape");
}

#[test]
fn mini_game_plan_never_turns_a_broken_page_or_an_incidental_script_into_a_game() {
    let config = br#"{"__ltMiniGame":{"entry":"/other.js"}}"#;
    let pages = br#"{"pages":["pages/index/index"],"__ltMiniGame":{"entry":"/game.js"}}"#;
    for entries in [
        vec![("/app-config.json", &config[..])],
        vec![
            ("/app-config.json", &pages[..]),
            ("/game.js", b"wx.createCanvas()"),
        ],
        vec![
            ("/app-service.js", &b"App({})"[..]),
            ("/game.js", b"module.exports=1"),
        ],
        vec![("/nested/game.js", &b"void 0"[..])],
    ] {
        let raw = MiniProgramPackage::build_plain_wxapkg(&entries).unwrap();
        let pkg = MiniProgramPackage::from_plain_wxapkg(&raw, "wx_unit").unwrap();
        let cfg = build_official_wx_config_json(&pkg, &MiniProgramLaunchContext::default(), None);
        assert!(cfg.get("__ltMiniGame").is_none());
    }
}

#[test]
fn modular_app_prioritizes_app_module_and_without_lib_md5_before_integrated_widgets() {
    use crate::protocol::{apply_attr_kv, WxaModuleInfo, WxaWidgetInfo};

    let mut meta = crate::MiniProgramMetadata::default();
    let version_json = serde_json::json!({
        "AppVersion": 1605,
        "VersionMD5": "00000000000000000000000000000012",
        "without_lib_md5": "00000000000000000000000000000013",
        "UseModule": 1,
        "widget_list": [
            {"package_type": 12, "wxapkg_md5": "00000000000000000000000000000012"}
        ],
        "module_list": [
            {
                "name": "__APP__",
                "md5": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                "without_lib_md5": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                "separated_plugin_list": [{"provider": "wx4d2deeab3aed6e5a", "inner_version": 1}]
            },
            {
                "name": "waimai-mt/",
                "md5": "cccccccccccccccccccccccccccccccc"
            }
        ]
    });
    apply_attr_kv(&mut meta, "WxaAppVersionInfo", &version_json.to_string());

    assert!(meta.use_module);
    assert_eq!(meta.without_lib_md5, "00000000000000000000000000000013");
    let app_mod = meta.modules.iter().find(|m| m.name == "__APP__").unwrap();
    assert!(app_mod.has_separated_plugins);
    assert_eq!(app_mod.without_lib_md5, "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb");

    let candidates = crate::main_package_short_candidates(&meta);
    assert_eq!(candidates[0], (13, Some("__APP__".to_string())));
    assert_eq!(candidates[1], (4, Some("__APP__".to_string())));
    assert!(candidates.iter().position(|c| c == &(12, None)).unwrap() > 1);

    assert_eq!(
        crate::lookup_main_md5(&meta).as_deref(),
        Some("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
    );
    assert_eq!(
        crate::lookup_package_md5(&meta, 13, Some("__APP__")).as_deref(),
        Some("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
    );
    assert_eq!(
        crate::lookup_package_md5(&meta, 4, Some("__APP__")).as_deref(),
        Some("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
    );
    assert_eq!(
        crate::lookup_package_md5(&meta, 12, None).as_deref(),
        Some("00000000000000000000000000000012")
    );

    // Modular app without separated_plugin_list prefers pt=4 before pt=13 and before pt=12.
    let plain_mod_meta = crate::MiniProgramMetadata {
        use_module: true,
        widgets: vec![WxaWidgetInfo {
            package_type: 12,
            md5: "99999999999999999999999999999999".to_string(),
        }],
        modules: vec![WxaModuleInfo {
            name: "__APP__".to_string(),
            md5: "11111111111111111111111111111111".to_string(),
            without_lib_md5: String::new(),
            has_separated_plugins: false,
            independent: false,
            widgets: vec![],
        }],
        ..Default::default()
    };
    let plain_candidates = crate::main_package_short_candidates(&plain_mod_meta);
    assert_eq!(plain_candidates[0], (4, Some("__APP__".to_string())));
    assert_eq!(
        crate::lookup_main_md5(&plain_mod_meta).as_deref(),
        Some("11111111111111111111111111111111")
    );
}

#[test]
fn modular_app_places_modular_pt4_before_integrated_pt22_widget() {
    let meta = MiniProgramMetadata {
        app_id: "wxde8ac0a21135c07d".to_string(),
        use_module: true,
        modules: vec![crate::WxaModuleInfo {
            name: "__APP__".to_string(),
            md5: "11111111111111111111111111111111".to_string(),
            without_lib_md5: String::new(),
            has_separated_plugins: false,
            independent: false,
            widgets: vec![crate::WxaWidgetInfo {
                package_type: 22,
                md5: "22222222222222222222222222222222".to_string(),
            }],
        }],
        ..Default::default()
    };
    let candidates = crate::main_package_short_candidates(&meta);
    assert_eq!(candidates[0], (4, Some("__APP__".to_string())));
    let pt4_pos = candidates.iter().position(|c| c == &(4, Some("__APP__".to_string()))).unwrap();
    let pt22_pos = candidates.iter().position(|c| c == &(22, None)).unwrap();
    assert!(pt4_pos < pt22_pos);
}

#[test]
fn meituan_style_app_with_empty_page_frame_and_split_bundles_parses_and_boots() {
    let raw = MiniProgramPackage::build_plain_wxapkg(&[
        (
            "/app-config.json",
            br#"{"entryPagePath":"index/pages/mt/mt.html","pages":["index/pages/mt/mt"]}"#,
        ),
        ("/page-frame.js", b""),
        ("/app-service.js", b"App({})"),
        ("/appservice.app.js", b"define('index/pages/mt/mt.js', function(){});"),
        ("/app-wxss.js", b"var __wxAppData={};"),
        ("/webview.app.js", b"$gwx('index/pages/mt/mt.wxml')();"),
        ("/common.app.js", b"var __common=1;"),
    ])
    .unwrap();
    let pkg = MiniProgramPackage::from_raw_wxapkg(&raw, "wxde8ac0a21135c07d").unwrap();
    let cfg = build_official_wx_config_json(&pkg, &MiniProgramLaunchContext::default(), None);
    assert_eq!(cfg["appId"], "wxde8ac0a21135c07d");
    assert_eq!(cfg["entryPagePath"], "index/pages/mt/mt.html");
}

#[test]
fn subpackage_page_configs_rewrite_skyline_renderer_to_webview() {
    let mut raw = serde_json::json!({
        "kangaroo-chat/pages/chat/index.html": {
            "renderer": "skyline",
            "window": {
                "renderer": { "default": "skyline" },
                "navigationBarTitleText": "客服"
            }
        },
        "kangaroo-chat/pages/web/index.html": {
            "renderer": "webview",
            "window": {
                "navigationBarTitleText": "网页"
            }
        }
    });
    let map = raw.as_object_mut().unwrap();
    runtime::normalize_webview_renderer_in_page_configs(map);
    assert_eq!(
        map["kangaroo-chat/pages/chat/index.html"]["renderer"],
        serde_json::json!("webview")
    );
    assert_eq!(
        map["kangaroo-chat/pages/chat/index.html"]["window"]["renderer"],
        serde_json::json!("webview")
    );
    assert_eq!(
        map["kangaroo-chat/pages/chat/index.html"]["window"]["navigationBarTitleText"],
        serde_json::json!("客服")
    );
    assert_eq!(
        map["kangaroo-chat/pages/web/index.html"]["renderer"],
        serde_json::json!("webview")
    );
}

#[test]
fn wxapkg_rejects_overlapping_entry_memory_bomb_and_header_table_overlap() {
    // Craft a tiny ~4 MiB body referenced by 70 overlapping entries (> 256 MiB cumulative unpacked).
    let shared_body = vec![0x41u8; 4 * 1024 * 1024];
    let entry_count = 70u32;
    let mut table = Vec::new();
    table.extend_from_slice(&entry_count.to_be_bytes());
    let mut names = Vec::new();
    for idx in 0..entry_count {
        names.push(format!("/chunk_{idx:03}.js"));
    }
    let table_len: usize = 4 + names.iter().map(|n| 4 + n.len() + 8).sum::<usize>();
    let data_start = 14 + table_len;
    for name in &names {
        table.extend_from_slice(&(name.len() as u32).to_be_bytes());
        table.extend_from_slice(name.as_bytes());
        table.extend_from_slice(&(data_start as u32).to_be_bytes());
        table.extend_from_slice(&(shared_body.len() as u32).to_be_bytes());
    }
    let mut bomb = Vec::with_capacity(14 + table.len() + shared_body.len());
    bomb.push(0xBE);
    bomb.extend_from_slice(&0u32.to_be_bytes());
    bomb.extend_from_slice(&(table.len() as u32).to_be_bytes());
    bomb.extend_from_slice(&(shared_body.len() as u32).to_be_bytes());
    bomb.push(0xED);
    bomb.extend_from_slice(&table);
    bomb.extend_from_slice(&shared_body);

    let err = MiniProgramPackage::from_plain_wxapkg(&bomb, "wx_bomb").unwrap_err();
    assert!(
        err.to_string().contains("unpacked payload exceeds size limit"),
        "unexpected error: {err}"
    );

    // Entry offset pointing inside the index table (< table_end) must also be rejected.
    let mut bad_offset = MiniProgramPackage::build_plain_wxapkg(&[("/a.js", b"hello();")]).unwrap();
    // Entry metadata layout: 18 (header+count) + 4 (name_len) + 5 ("/a.js") = 27 -> 4-byte offset
    bad_offset[27..31].copy_from_slice(&14u32.to_be_bytes());
    bad_offset[31..35].copy_from_slice(&4u32.to_be_bytes());
    assert!(MiniProgramPackage::from_plain_wxapkg(&bad_offset, "wx_bad_offset").is_err());

    // Header info_len = 2 (< 4 bytes needed for file_count) must be rejected.
    let mut bad_info_len = vec![0u8; 32];
    bad_info_len[0] = 0xBE;
    bad_info_len[5..9].copy_from_slice(&2u32.to_be_bytes());
    bad_info_len[9..13].copy_from_slice(&4u32.to_be_bytes());
    bad_info_len[13] = 0xED;
    assert!(MiniProgramPackage::from_plain_wxapkg(&bad_info_len, "wx_short_table").is_err());
}

#[test]
fn parses_widget_list_separated_plugins_for_page_apps() {
    let mut meta = crate::MiniProgramMetadata::default();
    crate::protocol::apply_attr_kv(
        &mut meta,
        "WxaAppVersionInfo",
        r#"{
            "AppVersion": 100,
            "VersionMD5": "mainmd5",
            "widget_list": [
                {
                    "package_type": 12,
                    "wxapkg_md5": "m12",
                    "separated_plugin_list": [
                        {"provider": "wxfa43a4a7041a84de", "inner_version": 7, "md5": "weui_md5"}
                    ]
                }
            ],
            "module_list": [
                {
                    "name": "__APP__",
                    "md5": "appmd5",
                    "widget_list": [
                        {
                            "package_type": 13,
                            "wxapkg_md5": "m13",
                            "separated_plugin_list": [
                                {"provider": "wx0354ba48aadc0ab2", "inner_version": 3, "md5": "kbone_md5"}
                            ]
                        }
                    ]
                }
            ]
        }"#,
    );
    assert!(meta.has_separated_plugins);
    assert!(meta.plugins.iter().any(|p| p.provider == "wxfa43a4a7041a84de" && p.inner_version == 7 && p.md5 == "weui_md5"));
    assert!(meta.plugins.iter().any(|p| p.provider == "wx0354ba48aadc0ab2" && p.inner_version == 3 && p.md5 == "kbone_md5"));
}

#[test]
fn extended_lib_weui_merges_routes_and_orders_view_scripts_before_page() {
    let mut main_pkg = MiniProgramPackage {
        app_id: "wxc026e7662ec26a3a".to_string(),
        files: Default::default(),
        config: crate::wxapkg::AppConfig {
            entry_page_path: Some("pages/index/index.html".to_string()),
            pages: vec!["pages/index/index".to_string()],
            ..Default::default()
        },
    };
    main_pkg
        .files
        .insert("/app-wxss.js".to_string(), b"/*main wxss*/".to_vec());
    main_pkg
        .files
        .insert("/common.app.js".to_string(), b"/*main common*/".to_vec());
    main_pkg
        .files
        .insert("/webview.app.js".to_string(), b"/*main webview*/".to_vec());

    let mut weui_files = std::collections::BTreeMap::new();
    weui_files.insert(
        "/__extended__/wxfa43a4a7041a84de/plugin.json".to_string(),
        br#"{"main":"index.js"}"#.to_vec(),
    );
    weui_files.insert(
        "/__extended__/wxfa43a4a7041a84de/app-service.js".to_string(),
        b"/*weui svc*/".to_vec(),
    );
    weui_files.insert(
        "/__extended__/wxfa43a4a7041a84de/app-wxss.js".to_string(),
        b"/*weui wxss*/".to_vec(),
    );
    weui_files.insert(
        "/__extended__/wxfa43a4a7041a84de/common.app.js".to_string(),
        b"/*weui common*/".to_vec(),
    );
    weui_files.insert(
        "/__extended__/wxfa43a4a7041a84de/webview.app.js".to_string(),
        b"/*weui webview*/".to_vec(),
    );
    weui_files.insert(
        "/__extended__/wxfa43a4a7041a84de/page-frame.js".to_string(),
        b"/*weui pf*/".to_vec(),
    );
    let weui_pkg = MiniProgramPackage {
        app_id: "wxfa43a4a7041a84de".to_string(),
        files: weui_files,
        config: Default::default(),
    };
    main_pkg.merge_plugin("wxfa43a4a7041a84de", weui_pkg);

    let mut ordinary_files = std::collections::BTreeMap::new();
    ordinary_files.insert("/appservice.js".to_string(), b"/*ord svc*/".to_vec());
    ordinary_files.insert("/pageframe.js".to_string(), b"/*ord pf*/".to_vec());
    let ordinary_pkg = MiniProgramPackage {
        app_id: "wxplug123".to_string(),
        files: ordinary_files,
        config: Default::default(),
    };
    main_pkg.merge_plugin("wxplug123", ordinary_pkg);

    assert!(main_pkg
        .get_file("/__plugins__/wxfa43a4a7041a84de/plugin.json")
        .is_some());

    let launch = crate::MiniProgramLaunchContext {
        app_id: "wxc026e7662ec26a3a".to_string(),
        ..Default::default()
    };
    let wx_cfg = crate::build_official_wx_config_json(&main_pkg, &launch, None);
    let plugs = wx_cfg["separatedPlugins"].as_array().unwrap();
    let weui_entry = plugs
        .iter()
        .find(|p| p["plugin_id"] == "wxfa43a4a7041a84de")
        .expect("weui separatedPlugins entry");
    assert_eq!(weui_entry["prefix_path"], serde_json::json!(""));
    let ord_entry = plugs
        .iter()
        .find(|p| p["plugin_id"] == "wxplug123")
        .expect("ordinary separatedPlugins entry");
    assert_eq!(ord_entry["prefix_path"], serde_json::json!("__plugins__/wxplug123"));

    let host = crate::MiniProgramVirtualHost {
        package: &main_pkg,
        launch: &launch,
        metadata: None,
    };
    assert_eq!(
        host.read_asset("/__extended__/wxfa43a4a7041a84de/appservice.js")
            .unwrap()
            .1,
        b"/*weui svc*/"
    );
    assert!(host
        .read_asset("/__extended__/wxfa43a4a7041a84de/plugin.json")
        .is_some());
    assert_eq!(
        host.read_asset("/pages/sub/__extended__/wxfa43a4a7041a84de/pageframe.js")
            .unwrap()
            .1,
        b"/*weui pf*/"
    );

    let plan = crate::collect_dual_page_scripts(&main_pkg, "pages/index/index");
    let scripts: Vec<&str> = plan["scripts"]
        .as_array()
        .unwrap()
        .iter()
        .filter_map(|v| v.as_str())
        .collect();
    let weui_wxss_pos = scripts
        .iter()
        .position(|s| *s == "/__plugins__/wxfa43a4a7041a84de/app-wxss.js")
        .expect("weui app-wxss.js present");
    let weui_wv_pos = scripts
        .iter()
        .position(|s| *s == "/__plugins__/wxfa43a4a7041a84de/webview.app.js")
        .expect("weui webview.app.js present");
    let main_wxss_pos = scripts
        .iter()
        .position(|s| *s == "/app-wxss.js")
        .expect("main app-wxss.js present");
    let ord_pf_pos = scripts
        .iter()
        .position(|s| *s == "/__plugins__/wxplug123/pageframe.js")
        .expect("ordinary plugin pageframe.js present");
    assert!(weui_wxss_pos < main_wxss_pos);
    assert!(weui_wv_pos < main_wxss_pos);
    assert!(main_wxss_pos < ord_pf_pos);
}

#[test]
fn extended_lib_split_package_fallback_synthesizes_service_and_view_entries() {
    let mut main_pkg = MiniProgramPackage {
        app_id: "wxc026e7662ec26a3a".to_string(),
        files: Default::default(),
        config: Default::default(),
    };
    let mut weui_files = std::collections::BTreeMap::new();
    weui_files.insert("/common.app.js".to_string(), b"/*w_common*/".to_vec());
    weui_files.insert("/appservice.app.js".to_string(), b"/*w_svc*/".to_vec());
    weui_files.insert("/app-wxss.js".to_string(), b"/*w_wxss*/".to_vec());
    weui_files.insert("/webview.app.js".to_string(), b"/*w_wv*/".to_vec());
    main_pkg.merge_plugin(
        "wxfa43a4a7041a84de",
        MiniProgramPackage {
            app_id: "wxfa43a4a7041a84de".to_string(),
            files: weui_files,
            config: Default::default(),
        },
    );
    let launch = crate::MiniProgramLaunchContext {
        app_id: "wxc026e7662ec26a3a".to_string(),
        ..Default::default()
    };
    let host = crate::MiniProgramVirtualHost {
        package: &main_pkg,
        launch: &launch,
        metadata: None,
    };
    let svc = String::from_utf8(
        host.read_asset("/__extended__/wxfa43a4a7041a84de/appservice.js")
            .expect("synthesized appservice.js")
            .1,
    )
    .unwrap();
    assert!(svc.contains("/*w_common*/"));
    assert!(svc.contains("/*w_svc*/"));
    assert!(svc.find("/*w_common*/").unwrap() < svc.find("/*w_svc*/").unwrap());

    let pf = String::from_utf8(
        host.read_asset("/__extended__/wxfa43a4a7041a84de/pageframe.js")
            .expect("synthesized pageframe.js")
            .1,
    )
    .unwrap();
    assert!(pf.contains("/*w_wxss*/"));
    assert!(pf.contains("/*w_common*/"));
    assert!(pf.contains("/*w_wv*/"));
}

#[test]
fn parses_client_js_ext_info_and_camelcase_separated_plugin_list() {
    let mut meta = MiniProgramMetadata::default();
    crate::protocol::apply_attr_kv(
        &mut meta,
        "WxaAppVersionInfo",
        r#"{
            "AppVersion": 42,
            "VersionMD5": "hostmd5",
            "separatedPluginList": [
                {"pluginId": "wxfa43a4a7041a84de", "inner_version": 0, "md5": ""}
            ],
            "client_js_ext_info": "{\"call_plugin_info\":[{\"appId\":\"wxfa43a4a7041a84de\",\"inner_version\":9,\"md5\":\"weuimd5\",\"prefix_path\":\"\"}]}"
        }"#,
    );
    assert!(meta.has_separated_plugins);
    let weui = meta
        .plugins
        .iter()
        .find(|p| p.provider == "wxfa43a4a7041a84de")
        .expect("weui plugin entry");
    assert_eq!(weui.inner_version, 9);
    assert_eq!(weui.md5, "weuimd5");
}

