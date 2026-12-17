//! Protocol-bridge dispatcher for Tier 1 & Tier 2 mobile extension features.

use std::sync::{
    atomic::{AtomicBool, Ordering},
    Arc,
};

use base64::{engine::general_purpose::STANDARD, Engine};
use serde::Deserialize;
use serde_json::{json, Value};
use wechat_ext_compat::{
    cat1_ext, ecosystem_ext, group_advanced, location_ext, msg_translate, profile_ext,
    status_notify_ext, voice_trans,
};
use wechat_protocol::wire;

use crate::guarded_client::NativeClientGuardedExt;
use crate::native_session::{classify, NativeSession, SessionError};

#[derive(Debug)]
pub(crate) enum MobileFeatureError {
    Session(SessionError),
    Detail(String),
}

fn classify_mobile_error(error: anyhow::Error) -> MobileFeatureError {
    if wechat_ext_rpc::is_session_rejected_any(&error) {
        return MobileFeatureError::Session(SessionError::ServiceRequiresApproval);
    }
    if let Some(rej) = wechat_ext_rpc::ExtensionServiceRejected::find(&error) {
        let top = error.to_string();
        let rej_str = rej.to_string();
        let detail = if top != rej_str && !top.trim().is_empty() {
            format!("{} (ret={}: {})", rej.service.label(), rej.code, top.trim())
        } else {
            format!("{} (ret={})", rej.service.label(), rej.code)
        };
        return MobileFeatureError::Detail(detail.chars().take(180).collect());
    }
    for cause in error.chain() {
        let msg = cause.to_string();
        if msg.contains("Unsupported native route") {
            return MobileFeatureError::Detail("本地路由未开放 (Unsupported native route)".into());
        }
        if msg.starts_with("Native shortlink HTTP status ") {
            return MobileFeatureError::Detail(format!("网络请求失败 ({msg})"));
        }
    }
    let fallback = classify(anyhow::anyhow!(error.to_string()));
    if matches!(fallback, SessionError::TransportUnavailable) {
        return MobileFeatureError::Detail("网络连接中断或超时，请重试".into());
    }
    let summary = error
        .to_string()
        .lines()
        .next()
        .unwrap_or("请求失败")
        .trim()
        .to_owned();
    let msg = if summary.is_empty() {
        "请求失败".into()
    } else {
        summary.chars().take(160).collect()
    };
    MobileFeatureError::Detail(msg)
}

const FINDER_VIDEO_MAX_BYTES: usize = 96 * 1024 * 1024;

fn finder_video_host_allowed(url: &reqwest::Url) -> bool {
    url.scheme() == "https"
        && url.host_str().is_some_and(|h| {
            h.ends_with(".qq.com") || h == "qq.com" || h.ends_with(".wechat.com") || h.ends_with(".weixin.qq.com")
        })
}

/// Download a Finder (视频号) MP4, decrypt its ISAAC64-XOR prefix when a `decode_key` is given,
/// and return a local temporary file path playable by AVPlayer.
async fn prepare_finder_video(media_url: &str, decode_key: Option<&str>) -> Result<String, MobileFeatureError> {
    let url = reqwest::Url::parse(media_url.trim())
        .map_err(|_| MobileFeatureError::Detail("视频地址无效".into()))?;
    if !finder_video_host_allowed(&url) {
        return Err(MobileFeatureError::Detail("视频地址不受信任".into()));
    }
    let key = decode_key
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .and_then(|s| s.parse::<u64>().ok())
        .filter(|k| *k != 0);
    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    for byte in media_url.as_bytes().iter().chain(decode_key.unwrap_or("").as_bytes()) {
        hash ^= u64::from(*byte);
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    let dir = std::env::temp_dir().join("xm-finder-cache");
    std::fs::create_dir_all(&dir).map_err(|e| MobileFeatureError::Detail(format!("无法创建缓存目录: {e}")))?;
    let path = dir.join(format!("{hash:016x}.mp4"));
    if path.metadata().map(|m| m.len() > 1024).unwrap_or(false) {
        return Ok(path.to_string_lossy().into_owned());
    }
    let client = reqwest::Client::builder()
        .timeout(std::time::Duration::from_secs(120))
        .redirect(reqwest::redirect::Policy::limited(3))
        .build()
        .map_err(|e| MobileFeatureError::Detail(e.to_string()))?;
    let resp = client
        .get(url)
        .header("User-Agent", "MicroMessenger/8.0.81 CFNetwork Darwin")
        .header("Referer", "https://channels.weixin.qq.com/")
        .send()
        .await
        .map_err(|e| MobileFeatureError::Detail(format!("视频下载失败: {e}")))?;
    if !resp.status().is_success() {
        return Err(MobileFeatureError::Detail(format!("视频下载失败 ({})", resp.status().as_u16())));
    }
    if resp.content_length().is_some_and(|l| l as usize > FINDER_VIDEO_MAX_BYTES) {
        return Err(MobileFeatureError::Detail("视频文件过大".into()));
    }
    let mut bytes = resp
        .bytes()
        .await
        .map_err(|e| MobileFeatureError::Detail(format!("视频下载失败: {e}")))?
        .to_vec();
    if bytes.len() > FINDER_VIDEO_MAX_BYTES {
        return Err(MobileFeatureError::Detail("视频文件过大".into()));
    }
    if let Some(seed) = key {
        let stream = wechat_media::channels::channels_prefix_keystream(seed);
        wechat_media::channels::apply_channels_prefix(&mut bytes, 0, &stream);
    }
    let tmp = path.with_extension("part");
    std::fs::write(&tmp, &bytes).map_err(|e| MobileFeatureError::Detail(format!("写入失败: {e}")))?;
    std::fs::rename(&tmp, &path).map_err(|e| MobileFeatureError::Detail(format!("写入失败: {e}")))?;
    Ok(path.to_string_lossy().into_owned())
}

const EMOJI_SEARCH_MAX_BYTES: usize = 4 * 1024 * 1024 + 16;

fn emoji_url_allowed(url: &reqwest::Url) -> bool {
    matches!(url.scheme(), "https" | "http")
        && matches!(
            url.host(),
            Some(url::Host::Domain(domain))
                if !domain.eq_ignore_ascii_case("localhost") && !domain.ends_with(".local")
        )
}

fn detected_emoji_ext(bytes: &[u8]) -> Option<&'static str> {
    if bytes.starts_with(b"GIF87a") || bytes.starts_with(b"GIF89a") {
        Some("gif")
    } else if bytes.starts_with(b"\x89PNG\r\n\x1a\n") {
        Some("png")
    } else if bytes.starts_with(&[0xff, 0xd8, 0xff]) {
        Some("jpg")
    } else if bytes.starts_with(b"wxgf") {
        Some("wxgf")
    } else if bytes.starts_with(b"RIFF") && bytes.get(8..12) == Some(b"WEBP") {
        Some("webp")
    } else {
        None
    }
}

async fn prepare_emoji_sticker(
    md5: Option<&str>,
    url: Option<&str>,
    encrypt_url: Option<&str>,
    aes_key: Option<&str>,
    thumb_url: Option<&str>,
    extern_url: Option<&str>,
) -> Result<String, MobileFeatureError> {
    let md5_s = md5.unwrap_or("").trim();
    let aes_s = aes_key.unwrap_or("").trim();
    let candidates: [(&str, Option<&str>, Option<&str>); 4] = [
        ("url", url, None),
        ("encrypt", encrypt_url, (!aes_s.is_empty()).then_some(aes_s)),
        ("extern", extern_url, (!aes_s.is_empty()).then_some(aes_s)),
        ("thumb", thumb_url, None),
    ];

    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    for part in [md5_s, url.unwrap_or(""), encrypt_url.unwrap_or(""), aes_s, extern_url.unwrap_or(""), thumb_url.unwrap_or("")] {
        hash ^= 0xff;
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
        for &b in part.as_bytes() {
            hash ^= u64::from(b);
            hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
        }
    }
    let dir = std::env::temp_dir().join("xm-emoji-search-cache");
    std::fs::create_dir_all(&dir).map_err(|e| MobileFeatureError::Detail(format!("无法创建表情缓存目录: {e}")))?;

    for ext in ["gif", "png", "jpg", "wxgf"] {
        let cached = dir.join(format!("{hash:016x}.{ext}"));
        if cached.metadata().map(|m| m.len() > 32).unwrap_or(false) {
            return Ok(cached.to_string_lossy().into_owned());
        }
    }

    let client = reqwest::Client::builder()
        .timeout(std::time::Duration::from_secs(30))
        .redirect(reqwest::redirect::Policy::limited(3))
        .build()
        .map_err(|e| MobileFeatureError::Detail(e.to_string()))?;

    let mut last_err: Option<String> = None;
    for (_, raw_opt, key_opt) in candidates {
        let Some(raw_url) = raw_opt.map(str::trim).filter(|s| !s.is_empty()) else {
            continue;
        };
        let Ok(parsed) = reqwest::Url::parse(raw_url) else {
            continue;
        };
        if !emoji_url_allowed(&parsed) {
            continue;
        }
        let resp = match client
            .get(parsed)
            .header("User-Agent", "MicroMessenger/8.0.81 CFNetwork Darwin")
            .send()
            .await
        {
            Ok(r) => r,
            Err(e) => {
                last_err = Some(format!("表情下载失败: {e}"));
                continue;
            }
        };
        if !resp.status().is_success() {
            last_err = Some(format!("表情下载失败 ({})", resp.status().as_u16()));
            continue;
        }
        if resp.content_length().is_some_and(|l| l as usize > EMOJI_SEARCH_MAX_BYTES) {
            last_err = Some("表情文件过大".into());
            continue;
        }
        let Ok(raw_bytes) = resp.bytes().await.map(|b| b.to_vec()) else {
            continue;
        };
        if raw_bytes.is_empty() || raw_bytes.len() > EMOJI_SEARCH_MAX_BYTES {
            continue;
        }

        let resolved: Option<Vec<u8>> = if crate::stickers::valid_original(&raw_bytes) {
            Some(raw_bytes)
        } else if let Some(key) = key_opt.and_then(crate::stickers::aes_key) {
            crate::stickers::decrypt_variants(&raw_bytes, &key, true, |plain| {
                crate::stickers::valid_original(&plain).then_some(plain)
            })
        } else {
            None
        };

        let Some(mut final_bytes) = resolved else {
            last_err = Some("表情格式不支持或解密失败".into());
            continue;
        };
        let Some(mut ext) = detected_emoji_ext(&final_bytes) else {
            continue;
        };
        if ext == "webp" {
            let Ok(img) = image::load_from_memory(&final_bytes) else {
                continue;
            };
            let mut png = Vec::new();
            if img.write_to(&mut std::io::Cursor::new(&mut png), image::ImageFormat::Png).is_err() {
                continue;
            }
            final_bytes = png;
            ext = "png";
        }
        let out_path = dir.join(format!("{hash:016x}.{ext}"));
        let tmp = out_path.with_extension("part");
        std::fs::write(&tmp, &final_bytes).map_err(|e| MobileFeatureError::Detail(format!("写入失败: {e}")))?;
        std::fs::rename(&tmp, &out_path).map_err(|e| MobileFeatureError::Detail(format!("写入失败: {e}")))?;
        return Ok(out_path.to_string_lossy().into_owned());
    }

    Err(MobileFeatureError::Detail(
        last_err.unwrap_or_else(|| "找不到可下载的表情地址".into()),
    ))
}

#[derive(Debug, Deserialize)]
#[serde(tag = "feature", rename_all = "snake_case")]
pub(crate) enum MobileFeatureCommand {
    PersonalQrcode {
        #[serde(default)]
        style: u32,
    },
    VoiceTranscribe {
        voice_id: String,
        #[serde(default)]
        msg_id: u32,
        #[serde(default)]
        new_msg_id: u64,
        #[serde(default)]
        from_user: String,
        #[serde(default)]
        to_user: String,
        #[serde(default)]
        scene: i32,
        #[serde(default = "default_sample_rate")]
        sample_rate: i32,
        #[serde(default)]
        encoded_base64: Option<String>,
    },
    TranslateText {
        text: String,
        #[serde(default)]
        chat_room_id: Option<String>,
        #[serde(default = "default_lang")]
        target_lang: String,
        #[serde(default = "default_u32_one")]
        scene: u32,
        #[serde(default)]
        client_msg_id: Option<u32>,
    },
    SendLocation {
        recipient: String,
        latitude: f64,
        longitude: f64,
        #[serde(default = "default_scale")]
        scale: i32,
        name: String,
        #[serde(default)]
        address: String,
        #[serde(default)]
        poi_id: Option<String>,
        #[serde(default)]
        operation_id: Option<String>,
    },
    GetPoiList {
        latitude: f64,
        longitude: f64,
        #[serde(default)]
        keyword: String,
    },
    TrackRoomEnter {
        chat_name: String,
    },
    TrackRoomRefresh {
        track_room_id: String,
        latitude: f64,
        longitude: f64,
        #[serde(default)]
        heading: f64,
        #[serde(default)]
        refresh_type: i32,
    },
    TrackRoomExit {
        track_room_id: String,
    },
    ChatroomTopMsg {
        room: String,
        pin: bool,
        #[serde(default)]
        new_msg_id: u64,
        #[serde(default = "default_u32_one")]
        msg_type: u32,
        #[serde(default)]
        summary: String,
        #[serde(default)]
        sender: String,
        #[serde(default)]
        create_time: u32,
        #[serde(default)]
        msg_str_id: String,
        #[serde(default)]
        client_buf_base64: Option<String>,
    },
    ChatroomTopMsgDetail {
        room: String,
        #[serde(default)]
        top_ids: Vec<u32>,
    },
    SetChatroomAdmin {
        room: String,
        usernames: Vec<String>,
        add: bool,
    },
    TransferChatroomOwner {
        room: String,
        new_owner: String,
    },
    ModChatroomAccessVerify {
        room: String,
        require_approval: bool,
    },
    GetOwnProfile,
    ModOwnProfile {
        #[serde(default)]
        nickname: Option<String>,
        #[serde(default)]
        signature: Option<String>,
        #[serde(default)]
        sex: Option<i32>,
        #[serde(default)]
        country: Option<String>,
        #[serde(default)]
        province: Option<String>,
        #[serde(default)]
        city: Option<String>,
    },
    ModPatSuffix {
        suffix: String,
    },
    UploadHdHeadImg {
        jpeg_base64: String,
    },
    GetOnlineInfo {
        #[serde(default = "default_lang")]
        language: String,
    },
    ExtDeviceAction {
        op: String,
        #[serde(default)]
        uuid: Option<String>,
        #[serde(default)]
        device_type: u32,
        #[serde(default)]
        client_version: u32,
        #[serde(default)]
        device_id_base64: Option<String>,
        #[serde(default)]
        enabled: bool,
    },
    BizProfileV2 {
        biz_username: String,
        #[serde(default)]
        offset_base64: Option<String>,
        #[serde(default = "default_page_size")]
        page_size: u32,
    },
    BizMenuClick {
        biz_username: String,
        #[serde(default)]
        button_id: u32,
        #[serde(default)]
        key: String,
        #[serde(default = "default_u32_one")]
        click_type: u32,
    },
    BizFollow {
        biz_username: String,
        follow: bool,
    },
    GlobalWebSearch {
        #[serde(default)]
        query: String,
        #[serde(default = "default_search_cat")]
        category: String,
        #[serde(default)]
        offset: u32,
    },
    TextStatusIcons,
    TextStatusHistories,
    TextStatusPublish {
        icon_id: String,
        #[serde(default)]
        icon_label: Option<String>,
        #[serde(default)]
        description: String,
        #[serde(default)]
        existing_id: Option<String>,
    },
    TextStatusClear {
        #[serde(default)]
        existing_id: Option<String>,
    },
    TingAction {
        op: String,
        #[serde(default)]
        listen_id: Option<String>,
        #[serde(default)]
        category_id: Option<String>,
        #[serde(default)]
        query: Option<String>,
        #[serde(default)]
        search_type: Option<u32>,
        #[serde(default)]
        session_buffer_base64: Option<String>,
        #[serde(default)]
        cancel_like: bool,
        #[serde(default)]
        item_type: Option<u32>,
        #[serde(default)]
        title: Option<String>,
        #[serde(default)]
        author: Option<String>,
        #[serde(default)]
        web_url: Option<String>,
        #[serde(default)]
        recommend_info_base64: Option<String>,
        #[serde(default)]
        top_listen_ids: Vec<String>,
        #[serde(default)]
        category_type: Option<u32>,
        #[serde(default)]
        list_type: Option<u32>,
        #[serde(default)]
        jump_category_id: Option<String>,
        #[serde(default)]
        discover_line_id: Option<String>,
        #[serde(default)]
        discover_id: Option<String>,
    },
    FinderAction {
        op: String,
        #[serde(default)]
        query: Option<String>,
        #[serde(default)]
        username: Option<String>,
        #[serde(default)]
        object_id: Option<u64>,
        #[serde(default)]
        nonce_id: Option<String>,
        #[serde(default)]
        last_buffer_base64: Option<String>,
        #[serde(default)]
        offset: u32,
    },
    WerunRank {
        #[serde(default)]
        rank_id: Option<String>,
    },
    #[serde(rename = "werun_profile", alias = "we_run_profile")]
    WerunProfile {
        #[serde(default)]
        username: Option<String>,
    },
    WerunLike {
        username: String,
        #[serde(default)]
        rank_id: Option<String>,
        like: bool,
    },
    CardPackList,
    MigrationInspectQr {
        raw_uri: String,
    },
    MigrationResolveQr {
        raw_uri: String,
    },
    MigrationStart {
        ticket_id: String,
        staging_dir: String,
    },
    MigrationPoll,
    MigrationCancel,
    MigrationAcceptMobile {
        #[serde(default)]
        phone_ip: String,
        #[serde(default)]
        contact_name: String,
        #[serde(default)]
        scene: u32,
        #[serde(default)]
        pc_name: String,
        #[serde(default)]
        wifi_name: String,
        #[serde(default)]
        local_ips: Vec<String>,
        staging_dir: String,
    },
    MigrationNotifyStop {
        #[serde(default)]
        code: u64,
        #[serde(default)]
        server_id: String,
    },
    MarkConversationUnread {
        peer: String,
        #[serde(default)]
        client_msg_id: Option<String>,
    },
    GroupAaDetail {
        peer: String,
        msg_id: String,
        packet_base64: String,
    },
    FinderExtAction {
        op: String,
        #[serde(default)]
        object_id: Option<u64>,
        #[serde(default)]
        nonce_id: Option<String>,
        #[serde(default)]
        username: Option<String>,
        #[serde(default)]
        content: Option<String>,
        #[serde(default)]
        topic: Option<String>,
        #[serde(default)]
        tab_type: u32,
        #[serde(default)]
        cancel: bool,
        #[serde(default)]
        last_buffer_base64: Option<String>,
    },
    TextStatusFriendsGet {
        #[serde(default)]
        usernames: Vec<String>,
    },
    TextStatusSocial {
        op: String,
        #[serde(default)]
        status_id: Option<String>,
        #[serde(default)]
        topic_id: Option<String>,
        #[serde(default)]
        username: Option<String>,
        #[serde(default)]
        cancel: bool,
    },
    EmojiStoreAction {
        op: String,
        #[serde(default)]
        query: Option<String>,
        #[serde(default)]
        product_id: Option<String>,
        #[serde(default)]
        chat_id: Option<String>,
        #[serde(default)]
        req_type: u32,
        #[serde(default)]
        cursor_base64: Option<String>,
        #[serde(default)]
        session_id: Option<String>,
    },
    TingAdvancedAction {
        op: String,
        #[serde(default)]
        listen_id: Option<String>,
        #[serde(default)]
        category_id: Option<String>,
        #[serde(default)]
        name: Option<String>,
        #[serde(default)]
        content: Option<String>,
        #[serde(default)]
        cancel: bool,
    },
    #[serde(rename = "ringback_action", alias = "ring_back_action")]
    RingBackAction {
        op: String,
        #[serde(default)]
        query: Option<String>,
        #[serde(default)]
        ring_id: Option<String>,
        #[serde(default)]
        ring_type: u32,
        #[serde(default)]
        finder_nonce_id: Option<String>,
        #[serde(default)]
        username: Option<String>,
        #[serde(default)]
        start_ts: u32,
        #[serde(default)]
        end_ts: u32,
        #[serde(default)]
        offset: u32,
        #[serde(default)]
        cli_min_seq: u64,
    },
    ChatRoomExtraAction {
        op: String,
        room: String,
        #[serde(default)]
        title: Option<String>,
        #[serde(default)]
        todo_id: Option<String>,
        #[serde(default)]
        usernames: Vec<String>,
        #[serde(default)]
        ticket: Option<String>,
        #[serde(default)]
        qrcode: Option<String>,
        #[serde(default)]
        enabled: bool,
    },
    MsgRemindAction {
        op: String,
        #[serde(default)]
        chat_name: Option<String>,
        #[serde(default)]
        title: Option<String>,
        #[serde(default)]
        desc: Option<String>,
        #[serde(default)]
        trigger_time: u32,
        #[serde(default)]
        new_msg_id: u64,
        #[serde(default)]
        msg_ids: Vec<u64>,
    },
    ContactDeepRemark {
        op: String,
        username: String,
        #[serde(default)]
        description: Option<String>,
        #[serde(default)]
        phones: Vec<String>,
        #[serde(default)]
        image_base64: Option<String>,
    },
    SnsExtraAction {
        op: String,
        #[serde(default)]
        tag_id: Option<u64>,
        #[serde(default)]
        tag_name: Option<String>,
        #[serde(default)]
        members: Vec<String>,
        #[serde(default)]
        feed_id: Option<u64>,
        #[serde(default)]
        op_type: u32,
        #[serde(default)]
        username: Option<String>,
        #[serde(default)]
        query: Option<String>,
        #[serde(default)]
        cover_base64: Option<String>,
    },
    FavStarAction {
        fav_id: u32,
        #[serde(default = "default_true")]
        star: bool,
    },
    #[serde(rename = "werun_ext_action", alias = "we_run_ext_action")]
    WeRunExtAction {
        op: String,
        #[serde(default)]
        username: Option<String>,
        #[serde(default)]
        cover_url: Option<String>,
        #[serde(default)]
        motto: Option<String>,
        #[serde(default)]
        flag: u32,
        #[serde(default)]
        follow: bool,
    },
    RcptInfoAction {
        op: String,
        #[serde(default)]
        node: Option<cat1_ext::RcptAddressNode>,
        #[serde(default)]
        raw_text: Option<String>,
    },
    PrivacySwitchAction {
        op: String,
        #[serde(default)]
        enabled: bool,
        #[serde(default)]
        function_id: u32,
        #[serde(default)]
        bit_mask: u64,
        #[serde(default)]
        bit_val: u64,
        #[serde(default)]
        begin_min: u32,
        #[serde(default)]
        end_min: u32,
        #[serde(default)]
        username: Option<String>,
    },
    LightToolAction {
        op: String,
        #[serde(default)]
        text: Option<String>,
    },
    FinderPrepareVideo {
        media_url: String,
        #[serde(default)]
        decode_key: Option<String>,
    },
    PrepareEmojiSticker {
        #[serde(default)]
        md5: Option<String>,
        #[serde(default)]
        url: Option<String>,
        #[serde(default)]
        encrypt_url: Option<String>,
        #[serde(default)]
        aes_key: Option<String>,
        #[serde(default)]
        thumb_url: Option<String>,
        #[serde(default)]
        extern_url: Option<String>,
    },
    ContactPrivacyGet {
        username: String,
    },
    ContactPrivacySet {
        username: String,
        #[serde(default)]
        chats_only: bool,
        #[serde(default)]
        hide_my_posts: bool,
        #[serde(default)]
        hide_their_posts: bool,
    },
    ContactPrivacyBatchGet {
        #[serde(default)]
        usernames: Vec<String>,
    },
    ContactBlockSet {
        username: String,
        blocked: bool,
    },
    ContactStarSet {
        username: String,
        starred: bool,
    },
    BizSearch {
        query: String,
        #[serde(default)]
        offset: u32,
    },
    ContactLabelManage {
        op: String,
        #[serde(default)]
        name: Option<String>,
        #[serde(default)]
        label_id: Option<u32>,
        #[serde(default)]
        label_ids: Vec<u32>,
        #[serde(default)]
        usernames: Vec<String>,
        #[serde(default)]
        add_to_label: bool,
    },
}

impl NativeSession {
    /// Build per-contact label assignments, adding or removing one label id.
    async fn label_assignments_for<F: Fn() -> anyhow::Result<()>>(
        &self,
        users: &[String],
        label_id: u32,
        add: bool,
        guard: &F,
    ) -> Result<Vec<wechat_protocol::contact_labels::ContactLabelAssignment>, MobileFeatureError> {
        let mut out = Vec::new();
        for raw in users.iter().take(100) {
            let u = raw.trim().to_owned();
            if u.is_empty() || u.contains('@') || u.chars().any(char::is_whitespace) {
                continue;
            }
            let reply = self
                .client
                .lookup_contacts_guarded(&[u.clone()], guard)
                .await
                .map_err(classify_mobile_error)?;
            let Some(record) = crate::directory::one_contact(reply, &u) else { continue };
            let mut ids = wechat_ext_compat::contact_labels::label_ids(&record).unwrap_or_default();
            if add {
                if !ids.contains(&label_id) && ids.len() < 256 {
                    ids.push(label_id);
                }
            } else {
                ids.retain(|&x| x != label_id);
            }
            out.push(wechat_protocol::contact_labels::ContactLabelAssignment {
                username: u,
                label_ids: ids,
            });
        }
        Ok(out)
    }
}

fn default_true() -> bool {
    true
}

fn default_sample_rate() -> i32 {
    16000
}
fn default_lang() -> String {
    "zh_CN".to_owned()
}
fn default_u32_one() -> u32 {
    1
}
fn default_scale() -> i32 {
    16
}
fn default_page_size() -> u32 {
    10
}
fn default_search_cat() -> String {
    "all".to_owned()
}

pub(crate) fn decode_mobile_command(feature: &str, params: Value) -> Result<MobileFeatureCommand, SessionError> {
    let mut obj = match params {
        Value::Object(map) => map,
        Value::Null => serde_json::Map::new(),
        _ => return Err(SessionError::InvalidPage),
    };
    obj.insert("feature".to_owned(), Value::String(feature.to_owned()));
    serde_json::from_value(Value::Object(obj)).map_err(|_| SessionError::InvalidPage)
}

impl NativeSession {
    pub(crate) async fn run_mobile_feature(
        &self,
        cmd: MobileFeatureCommand,
        allowed: Arc<AtomicBool>,
        scope: Arc<AtomicBool>,
    ) -> Result<Value, MobileFeatureError> {
        if let MobileFeatureCommand::MigrationInspectQr { raw_uri } = &cmd {
            let summary = ecosystem_ext::inspect_migration_qr(raw_uri);
            return Ok(json!({ "migrationQr": summary }));
        }

        self.ensure_identity().map_err(MobileFeatureError::Session)?;
        let lease = self
            .client
            .account_lease()
            .map_err(|e| MobileFeatureError::Session(classify(e)))?;
        let current = move || {
            lease.current() && allowed.load(Ordering::Acquire) && scope.load(Ordering::Acquire)
        };
        if !current() {
            return Err(MobileFeatureError::Session(SessionError::Terminal));
        }
        let guard = {
            let c = current.clone();
            move || -> anyhow::Result<()> {
                anyhow::ensure!(c(), "Mobile feature scope ended");
                Ok(())
            }
        };

        match cmd {
            MobileFeatureCommand::PersonalQrcode { style } => {
                let qr = profile_ext::fetch_personal_qrcode_guarded(&self.rpc, style, guard)
                    .await
                    .map_err(classify_mobile_error)?;
                Ok(json!({
                    "personalQrCode": {
                        "imageBase64": STANDARD.encode(&qr.image_bytes),
                        "style": qr.style,
                        "footerWording": qr.footer_wording,
                        "qrcodeUrl": qr.qrcode_url,
                    }
                }))
            }
            MobileFeatureCommand::VoiceTranscribe {
                voice_id,
                msg_id,
                new_msg_id,
                from_user,
                to_user,
                scene,
                sample_rate,
                encoded_base64,
            } => {
                let decoded_bytes = match encoded_base64 {
                    Some(ref b64) if !b64.trim().is_empty() => Some(
                        STANDARD
                            .decode(b64.trim())
                            .map_err(|_| MobileFeatureError::Session(SessionError::InvalidPage))?,
                    ),
                    _ => None,
                };
                let res = voice_trans::transcribe_voice_guarded(
                    &self.rpc,
                    voice_trans::VoiceTransInput {
                        voice_id: &voice_id,
                        msg_id,
                        new_msg_id,
                        from_user: &from_user,
                        to_user: &to_user,
                        scene,
                        sample_rate,
                        encoded_bytes: decoded_bytes.as_deref(),
                    },
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "voiceTranscript": res }))
            }
            MobileFeatureCommand::TranslateText {
                text,
                chat_room_id,
                target_lang,
                scene,
                client_msg_id,
            } => {
                let res = msg_translate::translate_texts_guarded(
                    &self.rpc,
                    &text,
                    chat_room_id.as_deref(),
                    &target_lang,
                    scene,
                    client_msg_id,
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "translatedText": res }))
            }
            MobileFeatureCommand::SendLocation {
                recipient,
                latitude,
                longitude,
                scale,
                name,
                address,
                poi_id,
                operation_id,
            } => {
                let created_at = wire::unix_time().map_err(classify_mobile_error)?;
                let op = operation_id
                    .filter(|s| !s.is_empty())
                    .unwrap_or_else(|| format!("loc-{created_at}-{recipient}"));
                let client_id = wire::client_message_id(op.as_bytes()).max(1);
                let (reply, xml) = location_ext::send_static_location_guarded(
                    &self.rpc,
                    &recipient,
                    latitude,
                    longitude,
                    scale,
                    &name,
                    &address,
                    poi_id.as_deref(),
                    client_id,
                    created_at,
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({
                    "locationSend": {
                        "accepted": reply.accepted,
                        "serverId": reply.server_message_id.unwrap_or_default(),
                        "xml": xml,
                    }
                }))
            }
            MobileFeatureCommand::GetPoiList {
                latitude,
                longitude,
                keyword,
            } => {
                let res = location_ext::get_poi_list_guarded(
                    &self.rpc,
                    latitude,
                    longitude,
                    &keyword,
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "poiList": res }))
            }
            MobileFeatureCommand::TrackRoomEnter { chat_name } => {
                let room_id = location_ext::enter_track_room_guarded(&self.rpc, &chat_name, guard)
                    .await
                    .map_err(classify_mobile_error)?;
                Ok(json!({ "trackRoomId": room_id }))
            }
            MobileFeatureCommand::TrackRoomRefresh {
                track_room_id,
                latitude,
                longitude,
                heading,
                refresh_type,
            } => {
                let ts = wire::unix_time().map_err(classify_mobile_error)?;
                let state = location_ext::refresh_track_room_guarded(
                    &self.rpc,
                    &track_room_id,
                    latitude,
                    longitude,
                    heading,
                    ts,
                    refresh_type,
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "trackRoomState": state }))
            }
            MobileFeatureCommand::TrackRoomExit { track_room_id } => {
                let destroyed =
                    location_ext::exit_track_room_guarded(&self.rpc, &track_room_id, guard)
                        .await
                        .map_err(classify_mobile_error)?;
                Ok(json!({ "trackRoomExited": true, "destroyed": destroyed }))
            }
            MobileFeatureCommand::ChatroomTopMsg {
                room,
                pin,
                new_msg_id,
                msg_type,
                summary,
                sender,
                create_time,
                msg_str_id,
                client_buf_base64,
            } => {
                let client_buf = client_buf_base64
                    .as_deref()
                    .filter(|s| !s.is_empty())
                    .and_then(|s| base64::Engine::decode(&base64::engine::general_purpose::STANDARD, s).ok());
                let top_id = group_advanced::set_chatroom_top_msg_guarded(
                    &self.rpc,
                    &room,
                    pin,
                    new_msg_id,
                    msg_type,
                    &summary,
                    &sender,
                    create_time,
                    &msg_str_id,
                    client_buf.as_deref(),
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "topId": top_id, "pinned": pin }))
            }
            MobileFeatureCommand::ChatroomTopMsgDetail { room, top_ids } => {
                let items = group_advanced::fetch_chatroom_top_msg_detail_guarded(
                    &self.rpc, &room, &top_ids, guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "topMessages": items }))
            }
            MobileFeatureCommand::SetChatroomAdmin {
                room,
                usernames,
                add,
            } => {
                group_advanced::set_chatroom_admin_guarded(
                    &self.rpc,
                    &room,
                    &usernames,
                    add,
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "ok": true }))
            }
            MobileFeatureCommand::TransferChatroomOwner { room, new_owner } => {
                group_advanced::transfer_chatroom_owner_guarded(
                    &self.rpc,
                    &room,
                    &new_owner,
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "ok": true }))
            }
            MobileFeatureCommand::ModChatroomAccessVerify {
                room,
                require_approval,
            } => {
                group_advanced::set_chatroom_access_verify_guarded(
                    &self.rpc,
                    &room,
                    require_approval,
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "ok": true }))
            }
            MobileFeatureCommand::GetOwnProfile => {
                let info = profile_ext::fetch_own_profile_guarded(&self.rpc, guard)
                    .await
                    .map_err(classify_mobile_error)?;
                Ok(json!({ "ownProfile": info }))
            }
            MobileFeatureCommand::ModOwnProfile {
                nickname,
                signature,
                sex,
                country,
                province,
                city,
            } => {
                profile_ext::update_own_profile_guarded(
                    &self.rpc,
                    profile_ext::OwnProfileUpdate {
                        nickname,
                        signature,
                        sex,
                        country,
                        province,
                        city,
                    },
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "ok": true }))
            }
            MobileFeatureCommand::ModPatSuffix { suffix } => {
                profile_ext::update_pat_suffix_guarded(&self.rpc, &suffix, guard)
                    .await
                    .map_err(classify_mobile_error)?;
                Ok(json!({ "ok": true }))
            }
            MobileFeatureCommand::UploadHdHeadImg { jpeg_base64 } => {
                let bytes = STANDARD
                    .decode(jpeg_base64.trim())
                    .map_err(|_| MobileFeatureError::Session(SessionError::InvalidPage))?;
                let (big, small) =
                    profile_ext::upload_hd_head_img_guarded(&self.rpc, &bytes, guard)
                        .await
                        .map_err(classify_mobile_error)?;
                Ok(json!({ "bigHeadImgUrl": big, "smallHeadImgUrl": small }))
            }
            MobileFeatureCommand::GetOnlineInfo { language } => {
                let info = profile_ext::fetch_online_info_guarded(&self.rpc, &language, guard)
                    .await
                    .map_err(classify_mobile_error)?;
                Ok(json!({ "onlineDevices": info }))
            }
            MobileFeatureCommand::ExtDeviceAction {
                op,
                uuid,
                device_type,
                client_version,
                device_id_base64,
                enabled,
            } => {
                match op.as_str() {
                    "info" => {
                        let detail = profile_ext::fetch_ext_device_info_guarded(
                            &self.rpc,
                            uuid.as_deref().unwrap_or(""),
                            guard,
                        )
                        .await
                        .map_err(classify_mobile_error)?;
                        Ok(json!({ "ok": true, "extDeviceInfo": detail }))
                    }
                    "logout" => {
                        profile_ext::logout_ext_device_guarded(
                            &self.rpc,
                            device_type,
                            client_version,
                            uuid.as_deref(),
                            guard,
                        )
                        .await
                        .map_err(classify_mobile_error)?;
                        Ok(json!({ "ok": true }))
                    }
                    "lock" | "unlock" => {
                        profile_ext::control_ext_device_lock_guarded(
                            &self.rpc,
                            op == "lock",
                            device_type,
                            uuid.as_deref(),
                            guard,
                        )
                        .await
                        .map_err(classify_mobile_error)?;
                        Ok(json!({ "ok": true }))
                    }
                    "autologin" => {
                        let dev_id = match device_id_base64 {
                            Some(ref b64) if !b64.trim().is_empty() => Some(
                                STANDARD
                                    .decode(b64.trim())
                                    .map_err(|_| MobileFeatureError::Session(SessionError::InvalidPage))?,
                            ),
                            _ => None,
                        };
                        profile_ext::oplog_ext_device_auto_login_guarded(
                            &self.rpc,
                            dev_id.as_deref(),
                            client_version,
                            uuid.as_deref(),
                            enabled,
                            guard,
                        )
                        .await
                        .map_err(classify_mobile_error)?;
                        Ok(json!({ "ok": true }))
                    }
                    "mute" => {
                        profile_ext::set_online_push_mute_guarded(&self.rpc, enabled, guard)
                            .await
                            .map_err(classify_mobile_error)?;
                        Ok(json!({ "ok": true }))
                    }
                    _ => Err(MobileFeatureError::Session(SessionError::InvalidPage)),
                }
            }
            MobileFeatureCommand::BizProfileV2 {
                biz_username,
                offset_base64,
                page_size,
            } => {
                let offset = match offset_base64 {
                    Some(ref b64) if !b64.trim().is_empty() => STANDARD
                        .decode(b64.trim())
                        .map_err(|_| MobileFeatureError::Session(SessionError::InvalidPage))?,
                    _ => Vec::new(),
                };
                let profile = ecosystem_ext::fetch_biz_profile_v2_guarded(
                    &self.rpc,
                    &biz_username,
                    &offset,
                    page_size,
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "bizProfile": profile }))
            }
            MobileFeatureCommand::BizMenuClick {
                biz_username,
                button_id,
                key,
                click_type,
            } => {
                ecosystem_ext::click_biz_menu_guarded(
                    &self.rpc,
                    &biz_username,
                    button_id,
                    &key,
                    click_type,
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "ok": true }))
            }
            MobileFeatureCommand::BizFollow {
                biz_username,
                follow,
            } => {
                let subscribed =
                    ecosystem_ext::set_biz_follow_guarded(&self.rpc, &biz_username, follow, guard)
                        .await
                        .map_err(classify_mobile_error)?;
                Ok(json!({
                    "bizFollow": {
                        "username": biz_username,
                        "isSubscribed": subscribed,
                    }
                }))
            }
            MobileFeatureCommand::GlobalWebSearch { query, category, offset } => {
                let reply = ecosystem_ext::global_web_search_paged_guarded(
                    &self.rpc,
                    &query,
                    &category,
                    offset,
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "webSearch": reply }))
            }
            MobileFeatureCommand::TextStatusIcons => {
                let reply = ecosystem_ext::text_status_icons_guarded(&self.rpc, guard)
                    .await
                    .map_err(classify_mobile_error)?;
                Ok(json!({ "textStatus": reply }))
            }
            MobileFeatureCommand::TextStatusHistories => {
                let reply = ecosystem_ext::text_status_histories_guarded(&self.rpc, guard)
                    .await
                    .map_err(classify_mobile_error)?;
                Ok(json!({ "textStatus": reply }))
            }
            MobileFeatureCommand::TextStatusPublish {
                icon_id,
                icon_label,
                description,
                existing_id,
            } => {
                let reply = ecosystem_ext::mod_text_status_guarded(
                    &self.rpc,
                    &icon_id,
                    icon_label.as_deref(),
                    &description,
                    false,
                    existing_id.as_deref(),
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "textStatus": reply }))
            }
            MobileFeatureCommand::TextStatusClear { existing_id } => {
                let reply = ecosystem_ext::delete_text_status_guarded(
                    &self.rpc,
                    existing_id.as_deref(),
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "textStatus": reply }))
            }
            MobileFeatureCommand::TingAction {
                op,
                listen_id,
                category_id,
                query,
                search_type,
                session_buffer_base64,
                cancel_like,
                item_type,
                title,
                author,
                web_url,
                recommend_info_base64,
                top_listen_ids,
                category_type,
                list_type,
                jump_category_id,
                discover_line_id,
                discover_id,
            } => {
                let reply = ecosystem_ext::ting_action_guarded(
                    &self.rpc,
                    ecosystem_ext::TingActionInput {
                        op: &op,
                        listen_id: listen_id.as_deref(),
                        category_id: category_id.as_deref(),
                        query: query.as_deref(),
                        search_type,
                        session_buffer_base64: session_buffer_base64.as_deref(),
                        cancel_like,
                        item_type,
                        title: title.as_deref(),
                        author: author.as_deref(),
                        web_url: web_url.as_deref(),
                        recommend_info_base64: recommend_info_base64.as_deref(),
                        top_listen_ids: &top_listen_ids,
                        category_type,
                        list_type,
                        jump_category_id: jump_category_id.as_deref(),
                        discover_line_id: discover_line_id.as_deref(),
                        discover_id: discover_id.as_deref(),
                    },
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "ting": reply }))
            }
            MobileFeatureCommand::FinderAction {
                op,
                query,
                username,
                object_id,
                nonce_id,
                last_buffer_base64,
                offset,
            } => {
                let reply = ecosystem_ext::finder_action_guarded(
                    &self.rpc,
                    &op,
                    query.as_deref(),
                    username.as_deref(),
                    object_id,
                    nonce_id.as_deref(),
                    last_buffer_base64.as_deref(),
                    offset,
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "finder": reply }))
            }
            MobileFeatureCommand::WerunRank { rank_id } => {
                let reply = ecosystem_ext::fetch_werun_rank_guarded(&self.rpc, rank_id.as_deref(), guard)
                    .await
                    .map_err(classify_mobile_error)?;
                Ok(json!({
                    "werunRank": reply.entries,
                    "werunMeta": {
                        "rankId": reply.rank_id,
                        "championCoverUrl": reply.champion_cover_url,
                        "championMotto": reply.champion_motto,
                        "donationUrl": reply.donation_url,
                        "myCoverUrl": reply.my_cover_url,
                    }
                }))
            }
            MobileFeatureCommand::WerunProfile { username } => {
                let profile = ecosystem_ext::fetch_werun_user_profile_guarded(
                    &self.rpc,
                    username.as_deref().unwrap_or(""),
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "werunProfile": profile }))
            }
            MobileFeatureCommand::WerunLike {
                username,
                rank_id,
                like,
            } => {
                ecosystem_ext::like_werun_friend_guarded(
                    &self.rpc,
                    &username,
                    rank_id.as_deref(),
                    like,
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "ok": true }))
            }
            MobileFeatureCommand::CardPackList => {
                let cards = ecosystem_ext::fetch_card_pack_guarded(&self.rpc, guard)
                    .await
                    .map_err(classify_mobile_error)?;
                Ok(json!({ "cardPack": cards }))
            }
            MobileFeatureCommand::MarkConversationUnread {
                peer,
                client_msg_id,
            } => {
                status_notify_ext::send_mark_unread_guarded(
                    &self.rpc,
                    &peer,
                    client_msg_id.as_deref().unwrap_or(""),
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "ok": true }))
            }
            MobileFeatureCommand::GroupAaDetail {
                peer,
                msg_id,
                packet_base64,
            } => {
                let packet = STANDARD
                    .decode(packet_base64.trim())
                    .map_err(|_| MobileFeatureError::Detail("无效的群收款报文".into()))?;
                let own = self
                    .client
                    .export_account_state()
                    .map_err(|e| MobileFeatureError::Session(classify(e)))?
                    .own_username
                    .clone();
                let (bill_no, group_id, sign, ver, payment_key) =
                    crate::message_projection::extract_group_aa_params(&packet, &own, &peer, &msg_id)
                        .ok_or_else(|| MobileFeatureError::Detail("无法解析群收款单号".into()))?;
                let detail = wechat_ext_payments::PaymentRpcClient::new(&self.rpc)
                    .guarded_group_aa_detail(
                        &bill_no,
                        &group_id,
                        1,
                        sign.as_deref(),
                        ver,
                        guard,
                    )
                    .await
                    .map_err(classify_mobile_error)?;
                let mut val = serde_json::to_value(&detail)
                    .map_err(|_| MobileFeatureError::Detail("群收款数据编码失败".into()))?;
                val["paymentKey"] = json!(payment_key);
                Ok(json!({ "groupAaDetail": val }))
            }
            MobileFeatureCommand::FinderExtAction {
                op,
                object_id,
                nonce_id,
                username,
                content,
                topic,
                tab_type,
                cancel,
                last_buffer_base64,
            } => {
                let reply = cat1_ext::finder_ext_action_guarded(
                    &self.rpc,
                    cat1_ext::FinderExtInput {
                        op: &op,
                        object_id,
                        nonce_id: nonce_id.as_deref(),
                        username: username.as_deref(),
                        content: content.as_deref(),
                        topic: topic.as_deref(),
                        tab_type,
                        cancel,
                        last_buffer_base64: last_buffer_base64.as_deref(),
                    },
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "finderExt": reply }))
            }
            MobileFeatureCommand::TextStatusFriendsGet { usernames } => {
                let list = ecosystem_ext::fetch_friends_text_statuses_guarded(
                    &self.rpc,
                    &usernames,
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "friendTextStatuses": list }))
            }
            MobileFeatureCommand::TextStatusSocial {
                op,
                status_id,
                topic_id,
                username,
                cancel,
            } => {
                let reply = cat1_ext::text_status_social_guarded(
                    &self.rpc,
                    &op,
                    status_id.as_deref(),
                    topic_id.as_deref(),
                    username.as_deref(),
                    cancel,
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "textStatusSocial": reply }))
            }
            MobileFeatureCommand::EmojiStoreAction {
                op,
                query,
                product_id,
                chat_id,
                req_type,
                cursor_base64,
                session_id,
            } => {
                let reply = cat1_ext::emoji_store_action_with_chat_guarded(
                    &self.rpc,
                    &op,
                    query.as_deref(),
                    product_id.as_deref(),
                    chat_id.as_deref(),
                    req_type,
                    cursor_base64.as_deref(),
                    session_id.as_deref(),
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "emojiStore": reply }))
            }
            MobileFeatureCommand::TingAdvancedAction {
                op,
                listen_id,
                category_id,
                name,
                content,
                cancel,
            } => {
                let reply = cat1_ext::ting_advanced_action_guarded(
                    &self.rpc,
                    &op,
                    listen_id.as_deref(),
                    category_id.as_deref(),
                    name.as_deref(),
                    content.as_deref(),
                    cancel,
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "tingAdvanced": reply }))
            }
            MobileFeatureCommand::RingBackAction {
                op,
                query,
                ring_id,
                ring_type,
                finder_nonce_id,
                username,
                start_ts,
                end_ts,
                offset,
                cli_min_seq,
            } => {
                let is_resolve = op == "resolve_finder";
                let reply = cat1_ext::ringback_action_guarded(
                    &self.rpc,
                    cat1_ext::RingBackActionInput {
                        op: &op,
                        query: query.as_deref(),
                        ring_id: ring_id.as_deref(),
                        ring_type,
                        finder_nonce_id: finder_nonce_id.as_deref(),
                        username: username.as_deref(),
                        start_ts,
                        end_ts,
                        offset,
                        cli_min_seq,
                    },
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                if is_resolve {
                    if let Some(media_url) = reply.items.first().and_then(|i| i.audio_url.as_deref()) {
                        let path = prepare_finder_video(media_url, reply.decode_key.as_deref()).await?;
                        return Ok(json!({ "ringBack": reply, "finderVideo": { "localPath": path } }));
                    }
                }
                Ok(json!({ "ringBack": reply }))
            }
            MobileFeatureCommand::ChatRoomExtraAction {
                op,
                room,
                title,
                todo_id,
                usernames,
                ticket,
                qrcode,
                enabled,
            } => {
                let reply = cat1_ext::chatroom_extra_action_guarded(
                    &self.rpc,
                    &op,
                    &room,
                    title.as_deref(),
                    todo_id.as_deref(),
                    &usernames,
                    ticket.as_deref(),
                    qrcode.as_deref(),
                    enabled,
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "chatRoomExtra": reply, "ok": true }))
            }
            MobileFeatureCommand::MsgRemindAction {
                op,
                chat_name,
                title,
                desc,
                trigger_time,
                new_msg_id,
                msg_ids,
            } => {
                let reply = cat1_ext::msg_remind_action_guarded(
                    &self.rpc,
                    &op,
                    chat_name.as_deref(),
                    title.as_deref(),
                    desc.as_deref(),
                    trigger_time,
                    new_msg_id,
                    &msg_ids,
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "msgRemind": reply }))
            }
            MobileFeatureCommand::ContactDeepRemark {
                op,
                username,
                description,
                phones,
                image_base64,
            } => {
                let img = match image_base64 {
                    Some(ref b64) if !b64.trim().is_empty() => Some(
                        STANDARD
                            .decode(b64.trim())
                            .map_err(|_| MobileFeatureError::Session(SessionError::InvalidPage))?,
                    ),
                    _ => None,
                };
                let reply = cat1_ext::contact_deep_remark_guarded(
                    &self.rpc,
                    &op,
                    &username,
                    description.as_deref(),
                    &phones,
                    img.as_deref(),
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "contactDeepRemark": reply, "ok": true }))
            }
            MobileFeatureCommand::SnsExtraAction {
                op,
                tag_id,
                tag_name,
                members,
                feed_id,
                op_type,
                username,
                query,
                cover_base64,
            } => {
                let cov = match cover_base64 {
                    Some(ref b64) if !b64.trim().is_empty() => Some(
                        STANDARD
                            .decode(b64.trim())
                            .map_err(|_| MobileFeatureError::Session(SessionError::InvalidPage))?,
                    ),
                    _ => None,
                };
                if op == "update_cover" {
                    let bytes = cov.as_deref().filter(|b| !b.is_empty()).ok_or_else(|| {
                        MobileFeatureError::Detail("请选择要上传的封面图片".into())
                    })?;
                    let (cover_url, cover_object_id) = self
                        .moments_update_cover(bytes, current.clone())
                        .await
                        .map_err(classify_mobile_error)?;
                    return Ok(json!({
                        "snsExtra": {
                            "tags": [],
                            "bgmTitles": [],
                            "withTaCount": 0,
                            "ok": true,
                            "coverUrl": cover_url,
                            "coverObjectId": cover_object_id,
                        },
                        "ok": true
                    }));
                }
                let reply = cat1_ext::sns_extra_action_guarded(
                    &self.rpc,
                    &op,
                    tag_id,
                    tag_name.as_deref(),
                    &members,
                    feed_id,
                    op_type,
                    username.as_deref(),
                    query.as_deref(),
                    cov.as_deref(),
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "snsExtra": reply, "ok": true }))
            }
            MobileFeatureCommand::FavStarAction { fav_id, star } => {
                let starred = cat1_ext::fav_star_action_guarded(&self.rpc, fav_id, star, guard)
                    .await
                    .map_err(classify_mobile_error)?;
                Ok(json!({ "favStar": starred, "ok": true }))
            }
            MobileFeatureCommand::WeRunExtAction {
                op,
                username,
                cover_url,
                motto,
                flag,
                follow,
            } => {
                let reply = cat1_ext::werun_ext_action_guarded(
                    &self.rpc,
                    &op,
                    username.as_deref(),
                    cover_url.as_deref(),
                    motto.as_deref(),
                    flag,
                    follow,
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "werunExt": reply, "ok": true }))
            }
            MobileFeatureCommand::RcptInfoAction {
                op,
                node,
                raw_text,
            } => {
                let reply = cat1_ext::rcpt_info_action_guarded(
                    &self.rpc,
                    &op,
                    node,
                    raw_text.as_deref(),
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "rcptInfo": reply }))
            }
            MobileFeatureCommand::PrivacySwitchAction {
                op,
                enabled,
                function_id,
                bit_mask,
                bit_val,
                begin_min,
                end_min,
                username,
            } => {
                let ok = cat1_ext::privacy_switch_action_guarded(
                    &self.rpc,
                    &op,
                    enabled,
                    function_id,
                    bit_mask,
                    bit_val,
                    begin_min,
                    end_min,
                    username.as_deref(),
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "ok": ok }))
            }
            MobileFeatureCommand::LightToolAction { op, text } => {
                let reply =
                    cat1_ext::light_tool_action_guarded(&self.rpc, &op, text.as_deref(), guard)
                        .await
                        .map_err(classify_mobile_error)?;
                Ok(json!({ "lightTool": reply }))
            }
            MobileFeatureCommand::FinderPrepareVideo { media_url, decode_key } => {
                let path = prepare_finder_video(&media_url, decode_key.as_deref()).await?;
                Ok(json!({ "finderVideo": { "localPath": path } }))
            }
            MobileFeatureCommand::PrepareEmojiSticker {
                md5,
                url,
                encrypt_url,
                aes_key,
                thumb_url,
                extern_url,
            } => {
                let path = prepare_emoji_sticker(
                    md5.as_deref(),
                    url.as_deref(),
                    encrypt_url.as_deref(),
                    aes_key.as_deref(),
                    thumb_url.as_deref(),
                    extern_url.as_deref(),
                )
                .await?;
                Ok(json!({ "preparedEmoji": { "localPath": path } }))
            }
            MobileFeatureCommand::ContactPrivacyGet { username } => {
                let state = cat1_ext::contact_privacy_get_guarded(&self.rpc, &username, guard)
                    .await
                    .map_err(classify_mobile_error)?;
                Ok(json!({ "contactPrivacy": state }))
            }
            MobileFeatureCommand::ContactPrivacySet {
                username,
                chats_only,
                hide_my_posts,
                hide_their_posts,
            } => {
                let state = cat1_ext::contact_privacy_set_guarded(
                    &self.rpc,
                    &username,
                    chats_only,
                    hide_my_posts,
                    hide_their_posts,
                    guard,
                )
                .await
                .map_err(classify_mobile_error)?;
                Ok(json!({ "contactPrivacy": state }))
            }
            MobileFeatureCommand::ContactPrivacyBatchGet { usernames } => {
                let batch = cat1_ext::contact_privacy_batch_get_guarded(&self.rpc, &usernames, guard)
                    .await
                    .map_err(classify_mobile_error)?;
                Ok(json!({ "contactPrivacyBatch": batch }))
            }
            MobileFeatureCommand::ContactBlockSet { username, blocked } => {
                let user = username.trim().to_owned();
                let own_account = self
                    .client
                    .export_account_state()
                    .map(|s| s.own_username.clone())
                    .unwrap_or_default();
                if user.is_empty()
                    || user.len() > 128
                    || user.chars().any(char::is_whitespace)
                    || user.ends_with("@chatroom")
                    || user.ends_with("@im.chatroom")
                    || (!own_account.is_empty() && user == own_account)
                {
                    return Err(MobileFeatureError::Session(SessionError::InvalidPage));
                }
                let final_blocked = if user.ends_with("@openim") {
                    let rpc = wechat_protocol::openim::oplog_request(
                        &wechat_protocol::openim::OpenImOplog::SetBlackList {
                            username: user.clone(),
                            on: blocked,
                        },
                    )
                    .map_err(classify_mobile_error)?;
                    let raw = self
                        .client
                        .contact_rpc_raw_guarded(&rpc, guard)
                        .await
                        .map_err(classify_mobile_error)?;
                    if wechat_protocol::protobuf::base_code(
                        &wechat_protocol::protobuf::decode(&raw).map_err(classify_mobile_error)?,
                    )
                    .map_err(classify_mobile_error)?
                        != 0
                    {
                        return Err(MobileFeatureError::Session(SessionError::Rejected));
                    }
                    match self.client.lookup_openim_contact_raw(&user, None, None).await {
                        Ok(detail_raw) => wechat_ext_compat::openim_ext::decode_openim_contact_detail(
                            &detail_raw,
                            &user,
                        )
                        .ok()
                        .and_then(|d| d.contact_type)
                        .map(|flag| flag & wechat_protocol::ContactMark::Block.bit() != 0)
                        .unwrap_or(blocked),
                        Err(_) => blocked,
                    }
                } else {
                    let reply = self
                        .client
                        .lookup_contacts_guarded(&[user.clone()], &guard)
                        .await
                        .map_err(classify_mobile_error)?;
                    let record = crate::directory::one_contact(reply, &user)
                        .ok_or(MobileFeatureError::Session(SessionError::InvalidPage))?;
                    if let Some(rpc) = wechat_protocol::contact_mark_request(
                        &record,
                        wechat_protocol::ContactMark::Block,
                        blocked,
                    )
                    .map_err(classify_mobile_error)?
                    {
                        let raw = self
                            .client
                            .contact_rpc_raw_guarded(&rpc, &guard)
                            .await
                            .map_err(classify_mobile_error)?;
                        let shape = wechat_protocol::GroupRpc {
                            cgi: rpc.cgi,
                            path: rpc.path.clone(),
                            body: Vec::new(),
                            opcode: Some(2),
                        };
                        let res = wechat_protocol::decode_group_mutation(&shape, &raw, &[])
                            .map_err(classify_mobile_error)?;
                        if res.uncertain || !res.accepted {
                            return Err(MobileFeatureError::Session(SessionError::Rejected));
                        }
                    }
                    match self.client.lookup_contacts_guarded(&[user.clone()], &guard).await {
                        Ok(readback) => crate::directory::one_contact(readback, &user)
                            .and_then(|entry| {
                                let bit = wechat_protocol::ContactMark::Block.bit();
                                wechat_ext_compat::contact_ops::primary_flags_covering(&entry, bit)
                                    .map(|f| f & bit != 0)
                            })
                            .unwrap_or(blocked),
                        Err(_) => blocked,
                    }
                };
                Ok(json!({
                    "contactBlock": {
                        "username": user,
                        "blocked": final_blocked
                    }
                }))
            }
            MobileFeatureCommand::ContactStarSet { username, starred } => {
                let user = username.trim().to_owned();
                let own_account = self
                    .client
                    .export_account_state()
                    .map(|s| s.own_username.clone())
                    .unwrap_or_default();
                if user.is_empty()
                    || user.len() > 128
                    || user.chars().any(char::is_whitespace)
                    || user.ends_with("@chatroom")
                    || user.ends_with("@im.chatroom")
                    || (!own_account.is_empty() && user == own_account)
                {
                    return Err(MobileFeatureError::Session(SessionError::InvalidPage));
                }
                let final_starred = if user.ends_with("@openim") {
                    let rpc = wechat_protocol::openim::oplog_request(
                        &wechat_protocol::openim::OpenImOplog::SetStar {
                            username: user.clone(),
                            on: starred,
                        },
                    )
                    .map_err(classify_mobile_error)?;
                    let raw = self
                        .client
                        .contact_rpc_raw_guarded(&rpc, &guard)
                        .await
                        .map_err(classify_mobile_error)?;
                    if wechat_protocol::protobuf::base_code(
                        &wechat_protocol::protobuf::decode(&raw).map_err(classify_mobile_error)?,
                    )
                    .map_err(classify_mobile_error)?
                        != 0
                    {
                        return Err(MobileFeatureError::Session(SessionError::Rejected));
                    }
                    starred
                } else {
                    let reply = self
                        .client
                        .lookup_contacts_guarded(&[user.clone()], &guard)
                        .await
                        .map_err(classify_mobile_error)?;
                    let record = crate::directory::one_contact(reply, &user)
                        .ok_or(MobileFeatureError::Session(SessionError::InvalidPage))?;
                    if let Some(rpc) = wechat_protocol::contact_mark_request(
                        &record,
                        wechat_protocol::ContactMark::Star,
                        starred,
                    )
                    .map_err(classify_mobile_error)?
                    {
                        let raw = self
                            .client
                            .contact_rpc_raw_guarded(&rpc, &guard)
                            .await
                            .map_err(classify_mobile_error)?;
                        let shape = wechat_protocol::GroupRpc {
                            cgi: rpc.cgi,
                            path: rpc.path.clone(),
                            body: Vec::new(),
                            opcode: Some(2),
                        };
                        let res = wechat_protocol::decode_group_mutation(&shape, &raw, &[])
                            .map_err(classify_mobile_error)?;
                        if res.uncertain || !res.accepted {
                            return Err(MobileFeatureError::Session(SessionError::Rejected));
                        }
                    }
                    match self.client.lookup_contacts_guarded(&[user.clone()], &guard).await {
                        Ok(readback) => crate::directory::one_contact(readback, &user)
                            .and_then(|entry| {
                                let bit = wechat_protocol::ContactMark::Star.bit();
                                wechat_ext_compat::contact_ops::primary_flags_covering(&entry, bit)
                                    .map(|f| f & bit != 0)
                            })
                            .unwrap_or(starred),
                        Err(_) => starred,
                    }
                };
                Ok(json!({ "contactStar": { "username": user, "starred": final_starred } }))
            }
            MobileFeatureCommand::BizSearch { query, offset } => {
                let reply =
                    ecosystem_ext::search_biz_accounts_guarded(&self.rpc, &query, offset, &guard)
                        .await
                        .map_err(classify_mobile_error)?;
                Ok(json!({ "webSearch": reply }))
            }
            MobileFeatureCommand::ContactLabelManage {
                op,
                name,
                label_id,
                label_ids,
                usernames,
                add_to_label,
            } => {
                use wechat_protocol::contact_labels as labels;
                let state = self
                    .client
                    .export_account_state()
                    .map_err(classify_mobile_error)?;
                let rejected = |raw: &[u8]| -> Result<(), MobileFeatureError> {
                    let f = wechat_protocol::protobuf::decode(raw).map_err(classify_mobile_error)?;
                    if wechat_protocol::protobuf::base_code(&f).map_err(classify_mobile_error)? != 0 {
                        return Err(MobileFeatureError::Session(SessionError::Rejected));
                    }
                    Ok(())
                };
                match op.as_str() {
                    "create" => {
                        let clean = name.as_deref().unwrap_or("").trim().to_owned();
                        labels::validate_label_name(&clean).map_err(classify_mobile_error)?;
                        let rpc = labels::add_labels_request(&state, &[clean.as_str()])
                            .map_err(classify_mobile_error)?;
                        let raw = self
                            .client
                            .contact_rpc_raw_guarded(&rpc, &guard)
                            .await
                            .map_err(classify_mobile_error)?;
                        rejected(&raw)?;
                        if !usernames.is_empty() {
                            let all = wechat_ext_compat::contact_labels::fetch_contact_labels_guarded(
                                &self.rpc, &guard,
                            )
                            .await
                            .map_err(classify_mobile_error)?;
                            if let Some(created) = all.iter().find(|l| l.name == clean) {
                                let assignments = self
                                    .label_assignments_for(&usernames, created.id, true, &guard)
                                    .await?;
                                if !assignments.is_empty() {
                                    let arpc = labels::modify_contact_labels_request(&state, &assignments)
                                        .map_err(classify_mobile_error)?;
                                    let araw = self
                                        .client
                                        .contact_rpc_raw_guarded(&arpc, &guard)
                                        .await
                                        .map_err(classify_mobile_error)?;
                                    rejected(&araw)?;
                                }
                            }
                        }
                        Ok(json!({ "ok": true }))
                    }
                    "rename" => {
                        let id = label_id.ok_or(MobileFeatureError::Session(SessionError::InvalidPage))?;
                        let clean = name.as_deref().unwrap_or("").trim().to_owned();
                        labels::validate_label_name(&clean).map_err(classify_mobile_error)?;
                        let rpc = labels::rename_label_request(
                            &state,
                            &labels::ContactLabel { id, name: clean },
                        )
                        .map_err(classify_mobile_error)?;
                        let raw = self
                            .client
                            .contact_rpc_raw_guarded(&rpc, &guard)
                            .await
                            .map_err(classify_mobile_error)?;
                        rejected(&raw)?;
                        Ok(json!({ "ok": true }))
                    }
                    "delete" => {
                        let mut ids = label_ids;
                        if let Some(id) = label_id {
                            if !ids.contains(&id) {
                                ids.push(id);
                            }
                        }
                        if ids.is_empty() {
                            return Err(MobileFeatureError::Session(SessionError::InvalidPage));
                        }
                        let rpc = labels::delete_labels_request(&state, &ids)
                            .map_err(classify_mobile_error)?;
                        let raw = self
                            .client
                            .contact_rpc_raw_guarded(&rpc, &guard)
                            .await
                            .map_err(classify_mobile_error)?;
                        rejected(&raw)?;
                        Ok(json!({ "ok": true }))
                    }
                    "set_members" => {
                        let id = label_id.ok_or(MobileFeatureError::Session(SessionError::InvalidPage))?;
                        let assignments = self
                            .label_assignments_for(&usernames, id, add_to_label, &guard)
                            .await?;
                        if assignments.is_empty() {
                            return Err(MobileFeatureError::Session(SessionError::InvalidPage));
                        }
                        let rpc = labels::modify_contact_labels_request(&state, &assignments)
                            .map_err(classify_mobile_error)?;
                        let raw = self
                            .client
                            .contact_rpc_raw_guarded(&rpc, &guard)
                            .await
                            .map_err(classify_mobile_error)?;
                        rejected(&raw)?;
                        Ok(json!({ "ok": true }))
                    }
                    _ => Err(MobileFeatureError::Session(SessionError::InvalidPage)),
                }
            }
            MobileFeatureCommand::MigrationInspectQr { .. }
            | MobileFeatureCommand::MigrationResolveQr { .. }
            | MobileFeatureCommand::MigrationStart { .. }
            | MobileFeatureCommand::MigrationPoll
            | MobileFeatureCommand::MigrationCancel
            | MobileFeatureCommand::MigrationAcceptMobile { .. }
            | MobileFeatureCommand::MigrationNotifyStop { .. } => unreachable!(),
        }
    }

    pub(crate) async fn resolve_migration_qr_guarded(
        &self,
        raw_uri: &str,
        allowed: Arc<AtomicBool>,
        scope: Arc<AtomicBool>,
    ) -> Result<ecosystem_ext::ResolvedConnectInfo, MobileFeatureError> {
        self.ensure_identity().map_err(MobileFeatureError::Session)?;
        let lease = self
            .client
            .account_lease()
            .map_err(|e| MobileFeatureError::Session(classify(e)))?;
        let guard = move || -> anyhow::Result<()> {
            anyhow::ensure!(
                lease.current() && allowed.load(Ordering::Acquire) && scope.load(Ordering::Acquire),
                "Mobile feature scope ended"
            );
            Ok(())
        };
        guard().map_err(|_| MobileFeatureError::Session(SessionError::Terminal))?;
        ecosystem_ext::resolve_migration_connect_info(&self.rpc, raw_uri, guard)
            .await
            .map_err(classify_mobile_error)
    }

    pub(crate) async fn create_migration_server_guarded(
        &self,
        addrs: &[ecosystem_ext::ConnectInfoEndpoint],
        pc_name: &str,
        wifi_name: &str,
        scene: u32,
        allowed: Arc<AtomicBool>,
        scope: Arc<AtomicBool>,
    ) -> Result<ecosystem_ext::CreatedMigrationServerTicket, MobileFeatureError> {
        self.ensure_identity().map_err(MobileFeatureError::Session)?;
        let lease = self
            .client
            .account_lease()
            .map_err(|e| MobileFeatureError::Session(classify(e)))?;
        let guard = move || -> anyhow::Result<()> {
            anyhow::ensure!(
                lease.current() && allowed.load(Ordering::Acquire) && scope.load(Ordering::Acquire),
                "Mobile feature scope ended"
            );
            Ok(())
        };
        guard().map_err(|_| MobileFeatureError::Session(SessionError::Terminal))?;
        ecosystem_ext::create_migration_pc_server_session(
            &self.rpc,
            addrs,
            pc_name,
            wifi_name,
            scene,
            guard,
        )
        .await
        .map_err(classify_mobile_error)
    }

    pub(crate) async fn send_migration_stop_notify_guarded(
        &self,
        code: u64,
        server_id: Option<&str>,
        allowed: Arc<AtomicBool>,
        scope: Arc<AtomicBool>,
    ) -> Result<(), MobileFeatureError> {
        self.ensure_identity().map_err(MobileFeatureError::Session)?;
        let lease = self
            .client
            .account_lease()
            .map_err(|e| MobileFeatureError::Session(classify(e)))?;
        let guard = move || -> anyhow::Result<()> {
            anyhow::ensure!(
                lease.current() && allowed.load(Ordering::Acquire) && scope.load(Ordering::Acquire),
                "Mobile feature scope ended"
            );
            Ok(())
        };
        guard().map_err(|_| MobileFeatureError::Session(SessionError::Terminal))?;
        status_notify_ext::send_migration_status_notify_guarded(&self.rpc, code, server_id, guard)
            .await
            .map_err(classify_mobile_error)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use wechat_ext_rpc::{ExtensionService, ExtensionServiceRejected};

    #[test]
    fn classify_mobile_error_surfaces_diagnostics_and_preserves_session_auth() {
        let auth_err = anyhow::Error::new(ExtensionServiceRejected::new(
            ExtensionService::Profile,
            -13,
        ));
        assert!(matches!(
            classify_mobile_error(auth_err),
            MobileFeatureError::Session(SessionError::ServiceRequiresApproval)
        ));

        let biz_err = anyhow::Error::new(ExtensionServiceRejected::new(
            ExtensionService::Ecosystem,
            -1,
        ))
        .context("invalid param");
        match classify_mobile_error(biz_err) {
            MobileFeatureError::Detail(msg) => {
                assert!(msg.contains("-1"), "missing ret code in {msg}");
                assert!(msg.contains("invalid param"), "missing err msg in {msg}");
            }
            other => panic!("unexpected variant: {other:?}"),
        }

        let route_err = anyhow::anyhow!("Unsupported native route");
        match classify_mobile_error(route_err) {
            MobileFeatureError::Detail(msg) => assert!(msg.contains("Unsupported native route")),
            other => panic!("unexpected variant: {other:?}"),
        }
    }
}
