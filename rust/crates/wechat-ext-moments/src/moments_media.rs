use serde::{Deserialize, Serialize};
use wechat_protocol::moments::{SnsCommentImageInfo, SnsEmojiInfo, SnsMediaKind, SnsMediaSource};

/// Non-secret display metadata. Source addresses are deliberately not serialized.
#[derive(Clone, Serialize, Deserialize)]
pub struct MomentMedia {
    /// Position within this exact authenticated object's media list.
    pub index: u32,
    /// Stable media-only fingerprint, unaffected by likes or comments.
    pub cache_key: String,
    /// Native media type value; not a guarantee of the downloaded file format.
    pub media_type: Option<u32>,
    /// Advertised display width, when finite and bounded; not a decode allocation.
    pub width: Option<u32>,
    /// Advertised display height, when finite and bounded.
    pub height: Option<u32>,
    /// Whether a supported preview source was supplied.
    pub preview_available: bool,
    /// Whether a supported original source was supplied.
    pub original_available: bool,
    /// Domain names only, for local failure diagnosis; never paths or queries.
    pub source_hosts: Vec<String>,
    /// Fixed reason when neither source can be admitted.
    pub unavailable_reason: Option<String>,
    #[serde(skip)]
    thumbnail: Option<MomentMediaSource>,
    #[serde(skip)]
    original: Option<MomentMediaSource>,
    #[serde(skip)]
    channels: Option<wechat_protocol::ChannelsPost>,
}

/// Source material retained only in the authenticated object's native memory.
/// It is deliberately not serializable or printable with Debug.
#[derive(Clone)]
pub struct MomentMediaSource {
    url: zeroize::Zeroizing<String>,
    cdn_url: zeroize::Zeroizing<String>,
    key: Option<zeroize::Zeroizing<u64>>,
    aes: bool,
}
impl MomentMediaSource {
    /// The admitted HTTPS locator, including conditionally bound SNS query fields.
    /// Never publish this value to UI, diagnostics or persistent logs.
    pub fn url(&self) -> &str {
        &self.url
    }

    /// The admitted locator with its original scheme preserved for Mars 10005 CDN
    /// download frames, matching upstream `SnsMediaSource::cdn_url()`.
    pub fn cdn_url(&self) -> &str {
        &self.cdn_url
    }

    /// Decode precisely the response-advertised encrypted range. Missing keys,
    /// conflicting modes and out-of-body lengths fail closed. No format guessing.
    pub fn decode(
        &self,
        bytes: &mut [u8],
        full: bool,
        prefix: Option<usize>,
    ) -> anyhow::Result<()> {
        use wechat_protocol::moments::SnsEncryption;
        let mode = match (full, prefix) {
            (true, None) => SnsEncryption::Whole,
            (false, None) => SnsEncryption::None,
            (false, Some(n)) => SnsEncryption::Prefix(n),
            (true, Some(_)) => anyhow::bail!("Conflicting Moments encryption"),
        };
        self.decode_encryption(bytes, mode)
    }

    /// Retain the mobile size and key checks before upstream decryption.
    pub fn decode_encryption(
        &self,
        bytes: &mut [u8],
        mode: wechat_protocol::moments::SnsEncryption,
    ) -> anyhow::Result<()> {
        use wechat_protocol::moments::SnsEncryption;
        anyhow::ensure!(
            bytes.len() <= 32 * 1024 * 1024 && !self.aes,
            "Unsupported Moments encryption"
        );
        match mode {
            SnsEncryption::None => return Ok(()),
            SnsEncryption::Prefix(n) => anyhow::ensure!(
                (1..=bytes.len()).contains(&n),
                "Invalid Moments encrypted length"
            ),
            SnsEncryption::Whole => {}
        }
        let key = self
            .key
            .as_ref()
            .ok_or_else(|| anyhow::anyhow!("Missing Moments key"))?;
        mode.decrypt(bytes, **key)
    }
}
impl MomentMedia {
    /// Adapt the already-resolved, authenticated video source to upstream range
    /// playback. Do not append idx/token a second time or infer keys from URLs.
    pub fn video_range_source(&self) -> Option<SnsMediaSource> {
        if self.media_type != Some(6) || self.channels.is_some() {
            return None;
        }
        let source = self.material(false)?;
        if source.aes {
            return None;
        }
        Some(SnsMediaSource {
            kind: SnsMediaKind::Video,
            url: source.cdn_url().to_owned(),
            key: 0,
            enc_idx: 0,
            token: String::new(),
            enc_key: source.key.as_deref().copied(),
            md5: None,
        })
    }

    /// Adapt the already-resolved, authenticated video cover source to upstream
    /// Moments CDN thumbnail download (`app_type=150`, `file_type=20205`).
    pub fn video_thumb_source(&self) -> Option<SnsMediaSource> {
        if self.media_type != Some(6) {
            return None;
        }
        let source = self.thumbnail.as_ref()?;
        if source.aes {
            return None;
        }
        Some(SnsMediaSource {
            kind: SnsMediaKind::Image,
            url: source.cdn_url().to_owned(),
            key: 0,
            enc_idx: 0,
            token: String::new(),
            enc_key: source.key.as_deref().copied(),
            md5: None,
        })
    }

    /// Resolve only a source retained from this object's XML, not a UI URL.
    pub fn source(&self, preview: bool) -> Option<&str> {
        self.material(preview).map(MomentMediaSource::url)
    }
    /// A shared Channels post must be freshly resolved, never opened from card URLs.
    pub fn channels_post(&self) -> Option<&wechat_protocol::ChannelsPost> {
        self.channels.as_ref()
    }
    /// Borrow account-bound native transport/decode material; never serialize it.
    pub fn material(&self, preview: bool) -> Option<&MomentMediaSource> {
        if preview && !self.preview_available {
            return None;
        }
        if preview {
            self.thumbnail.as_ref().or(self.original.as_ref())
        } else {
            self.original.as_ref().or(self.thumbnail.as_ref())
        }
    }
}

fn source_material_from_parts(
    kind: SnsMediaKind,
    raw: &str,
    token: &str,
    key_str: Option<&str>,
    enc_idx_str: Option<&str>,
    media_key: Option<u64>,
    aes: bool,
) -> anyhow::Result<MomentMediaSource> {
    let number = |s: Option<&str>| -> anyhow::Result<Option<u64>> {
        s.filter(|v| !v.is_empty())
            .map(|s| {
                anyhow::ensure!(
                    s.len() <= 20 && s.bytes().all(|b| b.is_ascii_digit()),
                    "Invalid Moments source parameter"
                );
                s.parse()
                    .map_err(|_| anyhow::anyhow!("Invalid Moments source parameter"))
            })
            .transpose()
    };
    let key = number(key_str)?.unwrap_or(0);
    let index = enc_idx_str
        .filter(|v| !v.is_empty())
        .map(|s| {
            let digits = s.strip_prefix('-').unwrap_or(s);
            anyhow::ensure!(
                !digits.is_empty() && s.len() <= 11 && digits.bytes().all(|b| b.is_ascii_digit()),
                "Invalid Moments source index"
            );
            s.parse::<i32>()
                .map_err(|_| anyhow::anyhow!("Invalid Moments source index"))
        })
        .transpose()?
        .unwrap_or(0);
    anyhow::ensure!(
        token.len() <= 8192 && !token.chars().any(char::is_control),
        "Invalid Moments source token"
    );
    let url = media_url(raw)?;
    // The source builder adds idx only for nonzero key/index, and token only
    // when present. It returns key zero unless both additions can be made.
    if key != 0 && index != 0 {
        let index = index.to_string();
        for (name, value) in [("idx", index.as_str()), ("token", token)] {
            if value.is_empty() {
                continue;
            }
            let existing: Vec<_> = url.query_pairs().filter(|(n, _)| n == name).collect();
            anyhow::ensure!(
                existing.len() <= 1 && existing.iter().all(|(_, v)| v == value),
                "Conflicting Moments source query"
            );
        }
    }
    // The mobile allowlist and conflict checks above are stricter than the
    // protocol builder. Delegate URL/key precedence, including video without token.
    let mut source = SnsMediaSource {
        kind,
        url: raw.to_owned(),
        key,
        enc_idx: index,
        token: token.to_owned(),
        enc_key: media_key,
        md5: None,
    };
    let request = source.request();
    use zeroize::Zeroize;
    source.token.zeroize();
    source.url.zeroize();
    source.key.zeroize();
    source.enc_key.zeroize();
    let (url, resolved_key) = request?;
    anyhow::ensure!(url.as_str().len() <= 16384, "Moments source too large");
    let cdn_url = if index == 0 || key == 0 {
        raw.to_owned()
    } else {
        let mut cdn = url.clone();
        if raw
            .trim_start()
            .as_bytes()
            .get(..7)
            .is_some_and(|p| p.eq_ignore_ascii_case(b"http://"))
        {
            let _ = cdn.set_scheme("http");
        }
        cdn.into()
    };
    anyhow::ensure!(cdn_url.len() <= 16384, "Moments CDN source too large");
    let key = (media_key.is_some() || key != 0).then_some(resolved_key);
    Ok(MomentMediaSource {
        url: zeroize::Zeroizing::new(url.into()),
        cdn_url: zeroize::Zeroizing::new(cdn_url),
        key: key.map(zeroize::Zeroizing::new),
        aes,
    })
}

fn source_material(
    node: roxmltree::Node<'_, '_>,
    raw: &str,
    media_key: Option<u64>,
) -> anyhow::Result<MomentMediaSource> {
    let video = node.has_tag_name("url")
        && node
            .parent_element()
            .and_then(|media| child(media, "type"))
            .and_then(|kind| kind.text())
            .is_some_and(|v| v.trim() == "6");
    source_material_from_parts(
        if video {
            SnsMediaKind::Video
        } else {
            SnsMediaKind::Image
        },
        raw,
        node.attribute("token").unwrap_or(""),
        node.attribute("key"),
        node.attribute("enc_idx"),
        media_key,
        node.attribute("aeskey").is_some_and(|key| !key.is_empty()),
    )
}

/// Non-secret display metadata for an image attached to a Moments comment.
#[derive(Clone, Serialize, Deserialize)]
pub struct MomentCommentImage {
    pub index: u32,
    pub cache_key: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub width: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub height: Option<u32>,
    pub preview_available: bool,
    pub original_available: bool,
    #[serde(default)]
    pub source_hosts: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub unavailable_reason: Option<String>,
    #[serde(skip)]
    thumbnail: Option<MomentMediaSource>,
    #[serde(skip)]
    original: Option<MomentMediaSource>,
}

impl MomentCommentImage {
    /// Borrow account-bound native transport/decode material; never serialize it.
    pub fn material(&self, preview: bool) -> Option<&MomentMediaSource> {
        if preview && !self.preview_available {
            return None;
        }
        if preview {
            self.thumbnail.as_ref().or(self.original.as_ref())
        } else {
            self.original.as_ref().or(self.thumbnail.as_ref())
        }
    }
}

/// Non-secret display metadata for a sticker/emoji attached to a Moments comment.
#[derive(Clone, Serialize, Deserialize)]
pub struct MomentCommentEmoji {
    pub index: u32,
    pub md5: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub width: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub height: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub size: Option<u32>,
    #[serde(default)]
    pub desc: String,
    pub available: bool,
    #[serde(skip)]
    url: Option<zeroize::Zeroizing<String>>,
    #[serde(skip)]
    thumb_url: Option<zeroize::Zeroizing<String>>,
    #[serde(skip)]
    encrypt_url: Option<zeroize::Zeroizing<String>>,
    #[serde(skip)]
    aes_key: Option<zeroize::Zeroizing<String>>,
    #[serde(skip)]
    extern_url: Option<zeroize::Zeroizing<String>>,
    #[serde(skip)]
    extern_md5: Option<String>,
}

impl MomentCommentEmoji {
    pub fn url(&self) -> Option<&str> {
        self.url.as_deref().map(String::as_str)
    }
    pub fn thumb_url(&self) -> Option<&str> {
        self.thumb_url.as_deref().map(String::as_str)
    }
    pub fn encrypt_url(&self) -> Option<&str> {
        self.encrypt_url.as_deref().map(String::as_str)
    }
    pub fn aes_key(&self) -> Option<&str> {
        self.aes_key.as_deref().map(String::as_str)
    }
    pub fn extern_url(&self) -> Option<&str> {
        self.extern_url.as_deref().map(String::as_str)
    }
    pub fn extern_md5(&self) -> Option<&str> {
        self.extern_md5.as_deref()
    }

    /// Bind inline EmojiInfo and refreshed CGI 697 records identically. Never
    /// mix credentials from different records or accept conflicting IDs.
    pub fn bind_metadata(
        &mut self,
        meta: &wechat_protocol::custom_stickers::CustomStickerMetadata,
    ) -> bool {
        if self.md5 != meta.id
            || (!meta.id.is_empty() && wechat_protocol::StickerId::parse(&meta.id).is_err())
        {
            return false;
        }
        let extra = wechat_ext_compat::media_ext::sticker_sources(meta);
        let bounded = |s: Option<&str>, max| {
            s.filter(|x| x.len() <= max)
                .map(str::trim)
                .filter(|x| !x.is_empty())
                .map(str::to_owned)
        };
        let url = |s: Option<&str>| admitted_emoji_url(bounded(s, 16384));
        self.url = url(meta.original_url.as_deref());
        self.thumb_url = url(meta.thumbnail_url.as_deref());
        self.encrypt_url = url(extra.encrypt_url.as_deref());
        self.aes_key = extra.aes_key.map(zeroize::Zeroizing::new);
        self.extern_url = url(extra.extern_url.as_deref());
        self.extern_md5 = extra.extern_md5;
        self.available = self.url.is_some()
            || self.thumb_url.is_some()
            || self.extern_url.is_some()
            || (self.encrypt_url.is_some() && self.aes_key.is_some())
            || !self.md5.is_empty();
        true
    }
}

fn pb_opt_str(
    fields: &[wechat_protocol::protobuf::Field],
    number: u32,
    limit: usize,
) -> Option<String> {
    wechat_protocol::protobuf::optional_data(fields, number)
        .ok()
        .flatten()
        .filter(|bytes| !bytes.is_empty() && bytes.len() <= limit)
        .and_then(|bytes| std::str::from_utf8(bytes).ok())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
}

// Numeric proto2 defaults and truncation must not manufacture a dimension.
fn checked_dimension(
    fields: &[wechat_protocol::protobuf::Field],
    n: u32,
    value: u32,
) -> Option<u32> {
    super::scalar32(fields, n)
        .ok()
        .flatten()
        .filter(|v| *v == value && (1..=32768).contains(v))
}

fn admitted_emoji_url(raw: Option<String>) -> Option<zeroize::Zeroizing<String>> {
    let raw = raw?;
    if wechat_ext_compat::media_ext::validate_ios_sticker_url(&raw).is_ok()
        || media_url(&raw).is_ok()
    {
        Some(zeroize::Zeroizing::new(raw))
    } else {
        None
    }
}

pub(super) fn parse_comment_image(
    index: u32,
    raw_bytes: &[u8],
    info: &SnsCommentImageInfo,
) -> anyhow::Result<MomentCommentImage> {
    anyhow::ensure!(
        raw_bytes.len() <= 64 * 1024,
        "Moments comment image too large"
    );
    let fields = wechat_protocol::protobuf::decode(raw_bytes)?;
    use wechat_protocol::protobuf as p;
    super::check_text(&fields, 1, &info.url, 16384)?;
    super::check_text(&fields, 2, &info.url_token, 8192)?;
    // The mobile layout puts dimensions at 3/4 and strings at 9..13;
    // the standard layout reverses those wire types. Never splice keys
    // and URLs across layouts, including the overloaded field 8.
    let mobile = fields.iter().any(|f| {
        matches!(
            (f.number, &f.value),
            (3 | 4, p::Value::Varint(_)) | (9..=13, p::Value::Bytes(_))
        )
    }) || info.thumb_enc_idx.trim_start().starts_with("https://")
        || info.thumb_enc_idx.trim_start().starts_with("http://");
    let standard = fields.iter().any(|f| {
        matches!(
            (f.number, &f.value),
            (3..=7, p::Value::Bytes(_)) | (9..=13, p::Value::Varint(_))
        )
    });
    anyhow::ensure!(!(standard && mobile), "Ambiguous Moments image layout");
    let legacy;
    let image = if mobile {
        let text = |number, limit| -> anyhow::Result<String> {
            let raw = p::optional_data(&fields, number)?.unwrap_or_default();
            anyhow::ensure!(raw.len() <= limit, "Oversized comment image field");
            Ok(std::str::from_utf8(raw)?.to_owned())
        };
        legacy = SnsCommentImageInfo {
            width: super::scalar32(&fields, 3)?.unwrap_or_default(),
            height: super::scalar32(&fields, 4)?.unwrap_or_default(),
            thumb_url: text(8, 16384)?,
            thumb_url_token: text(9, 8192)?,
            key: text(10, 64)?,
            enc_idx: text(11, 32)?,
            thumb_key: text(12, 64)?,
            thumb_enc_idx: text(13, 32)?,
            ..Default::default()
        };
        &legacy
    } else {
        for (number, value, limit) in [
            (3, &info.key, 64),
            (4, &info.enc_idx, 32),
            (5, &info.thumb_url, 16384),
            (6, &info.thumb_url_token, 8192),
            (7, &info.thumb_key, 64),
            (8, &info.thumb_enc_idx, 32),
        ] {
            super::check_text(&fields, number, value, limit)?;
        }
        info
    };
    let width = checked_dimension(&fields, if mobile { 3 } else { 9 }, image.width);
    let height = checked_dimension(&fields, if mobile { 4 } else { 10 }, image.height);
    let admit = |raw: Option<&str>, tok: &str, k: Option<&str>, idx: Option<&str>| {
        let host = raw
            .and_then(|v| url::Url::parse(v).ok())
            .and_then(|u| u.domain().filter(|h| h.len() <= 253).map(str::to_owned));
        let source = raw.and_then(|v| {
            source_material_from_parts(SnsMediaKind::Image, v, tok, k, idx, None, false).ok()
        });
        (source, host)
    };

    fn text(s: &str) -> Option<&str> {
        (!s.trim().is_empty()).then_some(s.trim())
    }
    let (original, orig_host) = admit(
        text(&info.url),
        info.url_token.trim(),
        text(&image.key),
        text(&image.enc_idx),
    );
    let (thumbnail, thumb_host) = admit(
        text(&image.thumb_url),
        image.thumb_url_token.trim(),
        text(&image.thumb_key),
        text(&image.thumb_enc_idx),
    );
    let mut source_hosts = Vec::new();
    for host in [thumb_host, orig_host].into_iter().flatten() {
        if !source_hosts.contains(&host) {
            source_hosts.push(host);
        }
    }
    let unavailable_reason = if original.is_none() && thumbnail.is_none() {
        Some(if source_hosts.is_empty() {
            "missing_source".to_owned()
        } else {
            "host_or_address_rejected".to_owned()
        })
    } else {
        None
    };

    Ok(MomentCommentImage {
        index,
        cache_key: hex::encode(wechat_protocol::crypto::sha256(raw_bytes)),
        width,
        height,
        preview_available: thumbnail.is_some() || original.is_some(),
        original_available: original.is_some() || thumbnail.is_some(),
        source_hosts,
        unavailable_reason,
        thumbnail,
        original,
    })
}

pub(super) fn parse_comment_emoji(
    index: u32,
    raw_bytes: &[u8],
    info: &SnsEmojiInfo,
) -> anyhow::Result<MomentCommentEmoji> {
    anyhow::ensure!(
        raw_bytes.len() <= 64 * 1024,
        "Moments comment emoji too large"
    );
    let fields = wechat_protocol::protobuf::decode(raw_bytes)?;
    use wechat_protocol::protobuf as p;
    super::check_text(&fields, 1, &info.md5, 128)?;
    let md5 = info.md5.trim().to_ascii_lowercase();
    let mut emoji = MomentCommentEmoji {
        index,
        available: wechat_protocol::StickerId::parse(&md5).is_ok(),
        md5,
        width: checked_dimension(&fields, 3, info.width as u32),
        height: checked_dimension(&fields, 4, info.height as u32),
        size: super::scalar32(&fields, 5)
            .ok()
            .flatten()
            .filter(|v| *v == info.size as u32 && *v <= 16 * 1024 * 1024),
        desc: if super::check_text(&fields, 6, &info.desc, 512).is_ok() {
            info.desc.trim().to_owned()
        } else {
            String::new()
        },
        url: None,
        thumb_url: None,
        encrypt_url: None,
        aes_key: None,
        extern_url: None,
        extern_md5: None,
    };
    if let Some(buf) = p::optional_data(&fields, 2)? {
        // A raw iOS EmojiInfo has a string ID, not the numeric length
        // of the standard buffer. Never reinterpret a broken length.
        let envelope = p::decode(buf)?;
        let raw = if matches!(p::optional(&envelope, 1)?, Some(p::Value::Varint(_))) {
            anyhow::ensure!(
                p::unbuffer(buf)? == info.info,
                "Comment emoji buffer mismatch"
            );
            &info.info[..]
        } else {
            buf
        };
        if let Ok(inner) = p::decode(raw) {
            let id = p::optional_data(&inner, 1)?.unwrap_or_default();
            anyhow::ensure!(id.len() <= 128, "Invalid comment emoji identity");
            let mut id = std::str::from_utf8(id)?.trim().to_ascii_lowercase();
            if id.is_empty() {
                id = emoji.md5.clone();
            }
            if emoji.md5.is_empty() {
                emoji.md5 = id.clone();
            }
            emoji.bind_metadata(&wechat_protocol::custom_stickers::CustomStickerMetadata {
                id,
                raw: raw.to_vec(),
                original_url: pb_opt_str(&inner, 2, 16384),
                thumbnail_url: pb_opt_str(&inner, 3, 16384),
            });
        }
    }
    Ok(emoji)
}

/// Admit known Moments CDN names and standard ports only. An HTTP source can
/// be upgraded on the same host/path to HTTPS, never downgraded on failure.
pub fn media_url(value: &str) -> anyhow::Result<url::Url> {
    use wechat_protocol::moments::{media_url as upstream_url, SNS_APPROVED_VIDEO_HOSTS};
    // Upstream upgrades both images and video to HTTPS; keep iOS host pinning.
    let url = upstream_url(value, SnsMediaKind::Image)?;
    let host = url.host_str().unwrap_or_default();
    let allowed = SNS_APPROVED_VIDEO_HOSTS.contains(&host)
        || matches!(
            host,
            "mmsns.qpic.cn"
                | "shmmsns.qpic.cn"
                | "szmmsns.qpic.cn"
                | "mmbiz.qpic.cn"
                | "wxsnsdy.video.qq.com"
                | "mmsns.c2c.wechat.com"
        );
    anyhow::ensure!(allowed, "Unsupported Moments media host");
    Ok(url)
}

fn child<'a, 'input>(
    node: roxmltree::Node<'a, 'input>,
    name: &str,
) -> Option<roxmltree::Node<'a, 'input>> {
    node.children().find(|v| v.has_tag_name(name))
}

pub(super) fn parse(doc: &roxmltree::Document<'_>) -> Vec<MomentMedia> {
    let root = container(doc);
    let Some(content) = child(root, "ContentObject") else {
        return vec![];
    };
    let Some(list) = media_list(content) else {
        return vec![];
    };
    list.children()
        .filter(|v| v.has_tag_name("media"))
        .take(128)
        .enumerate()
        .map(|(index, node)| {
            let finder = list
                .parent()
                .filter(|n| n.has_tag_name("finderFeed") || n.has_tag_name("finderMegaVideo"));
            let channels = finder.and_then(wechat_ext_compat::channels_ext::from_video_feed);
            let enc = child(node, "enc").filter(|n| n.text().is_some_and(|s| s.trim() == "1"));
            let media_key = enc
                .map(|n| n.attribute("key").unwrap_or("314159265").parse::<u64>())
                .transpose();
            let source = |name| {
                let source_node = child(node, name);
                let raw = source_node
                    .and_then(|v| v.text())
                    .map(str::trim)
                    .filter(|v| !v.is_empty());
                let host = raw
                    .filter(|v| v.len() <= 16384)
                    .and_then(|v| url::Url::parse(v).ok())
                    .and_then(|v| v.domain().filter(|h| h.len() <= 253).map(str::to_owned));
                let admitted = raw.and_then(|v| {
                    source_node.and_then(|n| {
                        media_key
                            .as_ref()
                            .ok()
                            .and_then(|key| source_material(n, v, *key).ok())
                    })
                });
                let reason = if admitted.is_some() {
                    None
                } else if host.is_some() {
                    Some("host_or_address_rejected")
                } else if raw.is_some() {
                    Some("invalid_address")
                } else {
                    Some("missing_source")
                };
                (admitted, host, reason)
            };
            let (original, original_host, original_issue) = if finder.is_some() {
                // A card locator is not a playback credential.
                (None, None, Some("missing_source"))
            } else {
                source("url")
            };
            let (thumbnail, thumbnail_host, thumbnail_issue) = if finder.is_some() {
                let cover = source("coverUrl");
                if cover.0.is_some() {
                    cover
                } else {
                    source("thumbUrl")
                }
            } else {
                source("thumb")
            };
            let mut source_hosts = Vec::new();
            for host in [thumbnail_host, original_host].into_iter().flatten() {
                if !source_hosts.contains(&host) {
                    source_hosts.push(host);
                }
            }
            let unavailable_reason =
                if original.is_none() && thumbnail.is_none() && channels.is_none() {
                    Some(
                        if source_hosts.is_empty() {
                            if [original_issue, thumbnail_issue].contains(&Some("invalid_address"))
                            {
                                "invalid_address"
                            } else {
                                "missing_source"
                            }
                        } else {
                            "host_or_address_rejected"
                        }
                        .to_owned(),
                    )
                } else {
                    None
                };
            let media_type = if channels.is_some() {
                Some(6)
            } else {
                child(node, "type")
                    .and_then(|v| v.text())
                    .and_then(|v| v.parse().ok())
            };
            MomentMedia {
                index: index as u32,
                cache_key: hex::encode(wechat_protocol::crypto::sha256(
                    doc.input_text()[finder.unwrap_or(node).range()].as_bytes(),
                )),
                media_type,
                width: dimension(node, "width"),
                height: dimension(node, "height"),
                // A video without a poster is opened explicitly; never download
                // its movie just to discover it cannot be an image preview.
                preview_available: thumbnail.is_some()
                    || (original.is_some() && media_type != Some(6)),
                original_available: channels.is_some() || original.is_some() || thumbnail.is_some(),
                source_hosts,
                unavailable_reason,
                thumbnail,
                original,
                channels,
            }
        })
        .collect()
}

fn dimension(node: roxmltree::Node<'_, '_>, name: &str) -> Option<u32> {
    let text = child(node, "size")
        .and_then(|size| size.attribute(name))
        .or_else(|| child(node, name).and_then(|value| value.text()))?;
    if text.len() > 32 {
        return None;
    }
    let value = text.parse::<f64>().ok()?;
    (value.is_finite() && (1.0..=32768.0).contains(&value)).then(|| value.round() as u32)
}

/// A display card, separate from playable media and its private source material.
#[derive(Clone, Serialize, Deserialize)]
pub struct MomentShare {
    /// Fixed display kind (e.g. article, link, channels, channels_mega_video, channels_live,
    /// finder_card, finder_topic, finder_shop, music, ting_listen, ting_category, note,
    /// chat_history, stream_video, mini_program, lite_app, sticker_pack, coupon, game, app_share).
    pub kind: String,
    /// Received title or Channels description, never the post author's text.
    pub title: String,
    /// Received source nickname; empty when not advertised.
    pub source: String,
    /// A bounded public article address, never a signed media locator.
    pub public_url: Option<String>,
    /// Optional secondary line (singer, digest, price, author, etc.).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub subtitle: Option<String>,
    /// Optional album name for music shares.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub album: Option<String>,
    /// Optional validated HTTP/HTTPS web URL for ordinary links, music, or share cards.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub web_url: Option<String>,
    /// Optional validated HTTP/HTTPS direct audio or video stream URL.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub audio_url: Option<String>,
    /// Optional validated HTTP/HTTPS low-bandwidth audio URL.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub low_audio_url: Option<String>,
    /// Optional validated HTTP/HTTPS cover thumbnail URL.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cover_url: Option<String>,
    /// Optional source app display name (`<appInfo><appName>`).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub app_name: Option<String>,
    /// Optional source app ID (`<appInfo><id>` or `appUserName` / `liteAppId`).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub app_id: Option<String>,
    /// Optional duration in milliseconds for music/audio shares.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub duration_ms: Option<u32>,
    /// Raw `ContentObject/contentStyle` integer when present.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub content_style: Option<u32>,
    /// Optional item identifier (`mid`, `listenId`, `categoryId`, `objectId`, etc.).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub item_id: Option<String>,
    /// Optional Mini Program original username (`gh_xxx@app`) for `mini_program` shares.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub mini_program_username: Option<String>,
    /// Optional Mini Program entry page path for `mini_program` shares.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub mini_program_page_path: Option<String>,
    /// Optional Mini Program version number for `mini_program` shares.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub mini_program_version: Option<u32>,
}

fn leaf(node: roxmltree::Node<'_, '_>, name: &str, maximum: usize) -> Option<String> {
    use wechat_ext_compat::xml_read;
    let text = xml_read::leaf(xml_read::child(node, name)?)?;
    let text = text.trim();
    (!text.is_empty() && text.len() <= maximum && !text.chars().any(char::is_control))
        .then(|| text.to_owned())
}

fn leaf_multiline(node: roxmltree::Node<'_, '_>, name: &str, maximum: usize) -> Option<String> {
    use wechat_ext_compat::xml_read;
    let text = xml_read::leaf(xml_read::child(node, name)?)?;
    let text = text.trim();
    (!text.is_empty()
        && text.len() <= maximum
        && !text
            .chars()
            .any(|c| c.is_control() && !matches!(c, '\n' | '\r' | '\t')))
    .then(|| text.to_owned())
}

fn unique_child<'a, 'input>(
    node: roxmltree::Node<'a, 'input>,
    name: &str,
) -> Option<roxmltree::Node<'a, 'input>> {
    let mut nodes = node
        .children()
        .filter(|n| n.is_element() && n.tag_name().namespace().is_none() && n.has_tag_name(name));
    let first = nodes.next()?;
    nodes.next().is_none().then_some(first)
}

fn first_child<'a, 'input>(
    node: roxmltree::Node<'a, 'input>,
    name: &str,
) -> Option<roxmltree::Node<'a, 'input>> {
    node.children()
        .find(|n| n.is_element() && n.tag_name().namespace().is_none() && n.has_tag_name(name))
}

fn public_article(value: &str) -> Option<String> {
    if value.len() > 8192
        || value.chars().any(|c| c.is_control() || c.is_whitespace())
        || value.contains('\\')
    {
        return None;
    }
    let mut url = url::Url::parse(value).ok()?;
    if !matches!(url.scheme(), "http" | "https")
        || url.host_str() != Some("mp.weixin.qq.com")
        || !url.username().is_empty()
        || url.password().is_some()
        || url.port_or_known_default() != Some(if url.scheme() == "http" { 80 } else { 443 })
        || !(url.path() == "/s" || url.path().starts_with("/s/"))
    {
        return None;
    }
    // Keep only public article identifiers/tracking fields. Native account
    // tokens and fragment data must not be exported with the display card.
    let public_fields = [
        "__biz",
        "mid",
        "idx",
        "sn",
        "chksm",
        "scene",
        "subscene",
        "srcid",
        "from",
        "isappinstalled",
        "clicktime",
        "enterid",
        "ascene",
        "wx_header",
        "lang",
    ];
    let query: Vec<(String, String)> = url
        .query_pairs()
        .filter(|(name, value)| {
            public_fields.contains(&name.as_ref()) && !value.chars().any(char::is_control)
        })
        .map(|(name, value)| (name.into_owned(), value.into_owned()))
        .collect();
    url.set_query(None);
    if !query.is_empty() {
        url.query_pairs_mut().extend_pairs(query);
    }
    url.set_fragment(None);
    url.set_scheme("https").ok()?;
    Some(url.into())
}

fn share_http_url(value: &str) -> Option<String> {
    let trimmed = value.trim();
    if trimmed.is_empty()
        || trimmed.len() > 8192
        || trimmed.chars().any(|c| c.is_control() || c.is_whitespace())
        || trimmed.contains('\\')
    {
        return None;
    }
    let url = url::Url::parse(trimmed).ok()?;
    if !matches!(url.scheme(), "http" | "https")
        || url
            .host_str()
            .is_none_or(|h| h.is_empty() || h.contains('%'))
        || !url.username().is_empty()
        || url.password().is_some()
        || url.port() == Some(0)
    {
        return None;
    }
    let out: String = url.into();
    (out.len() <= 8192).then_some(out)
}

fn first_media_node<'a, 'input>(
    content: roxmltree::Node<'a, 'input>,
) -> Option<roxmltree::Node<'a, 'input>> {
    unique_child(content, "mediaList").and_then(|list| {
        list.children().find(|n| {
            n.is_element() && n.tag_name().namespace().is_none() && n.has_tag_name("media")
        })
    })
}

fn first_node_url(nodes: &[Option<roxmltree::Node<'_, '_>>], tags: &[&str]) -> Option<String> {
    for node in nodes.iter().flatten() {
        for tag in tags {
            if let Some(val) = leaf(*node, tag, 8192).and_then(|s| share_http_url(&s)) {
                return Some(val);
            }
        }
    }
    None
}

fn all_media_nodes<'a, 'input>(
    node: Option<roxmltree::Node<'a, 'input>>,
) -> Vec<roxmltree::Node<'a, 'input>> {
    let Some(node) = node else {
        return Vec::new();
    };
    let mut out = Vec::new();
    if let Some(list) = unique_child(node, "mediaList") {
        for item in list.children().filter(|n| {
            n.is_element() && n.tag_name().namespace().is_none() && n.has_tag_name("media")
        }) {
            out.push(item);
        }
    }
    out
}

fn first_media_tag_url(nodes: &[roxmltree::Node<'_, '_>], tags: &[&str]) -> Option<String> {
    for node in nodes {
        for tag in tags {
            if let Some(val) = leaf(*node, tag, 8192).and_then(|s| share_http_url(&s)) {
                return Some(val);
            }
        }
    }
    None
}

#[derive(Default)]
struct DecodedListenItem {
    listen_id: Option<String>,
    title: Option<String>,
    author: Option<String>,
    album: Option<String>,
    cover_url: Option<String>,
    audio_url: Option<String>,
    low_audio_url: Option<String>,
    web_url: Option<String>,
    app_id: Option<String>,
    mid: Option<String>,
    duration_ms: Option<u32>,
}

fn looks_like_audio_url(url: &str) -> bool {
    let lower = url.to_ascii_lowercase();
    let path_part = lower.split(['?', '#']).next().unwrap_or(&lower);
    [
        ".mp3", ".m4a", ".aac", ".flac", ".ogg", ".wav", ".opus", ".m3u8",
    ]
    .iter()
    .any(|ext| path_part.ends_with(ext))
        || [
            "ws.stream.qqmusic.qq.com",
            "dl.stream.qqmusic.qq.com",
            "isure.stream.qqmusic.qq.com",
            "aqqmusic.tc.qq.com",
            "c6.y.qq.com",
            "stream.qqmusic.qq.com",
            "szstream.qqmusic.qq.com",
            "fcg_pyq_play",
            "m7.music.126.net",
            "m8.music.126.net",
            "m10.music.126.net",
            "music.126.net/song/media",
            "/playurl",
            "streamdataurl",
        ]
        .iter()
        .any(|pat| lower.contains(pat))
}

fn looks_like_cover_url(url: &str) -> bool {
    let lower = url.to_ascii_lowercase();
    let path_part = lower.split(['?', '#']).next().unwrap_or(&lower);
    [".jpg", ".jpeg", ".png", ".webp", ".gif"]
        .iter()
        .any(|ext| path_part.ends_with(ext))
        || [
            "photo_new",
            "y.gtimg.cn",
            "p1.music.126.net",
            "p2.music.126.net",
            "cover",
            "album",
        ]
        .iter()
        .any(|pat| lower.contains(pat))
}

fn scan_listen_submessage(bytes: &[u8], depth: u8, out: &mut DecodedListenItem) {
    if depth > 2 || bytes.is_empty() || bytes.len() > 64 * 1024 {
        return;
    }
    let Ok(fields) = wechat_protocol::protobuf::decode(bytes) else {
        return;
    };
    for field in fields {
        if let wechat_protocol::protobuf::Value::Bytes(raw) = &field.value {
            if let Ok(text) = std::str::from_utf8(raw) {
                let trimmed = text.trim();
                if !trimmed.is_empty()
                    && trimmed.len() <= 8192
                    && !trimmed.chars().any(char::is_control)
                {
                    if let Some(url) = share_http_url(trimmed) {
                        if looks_like_audio_url(&url) {
                            if out.audio_url.is_none() {
                                out.audio_url = Some(url);
                            } else if out.low_audio_url.is_none() {
                                out.low_audio_url = Some(url);
                            }
                        } else if looks_like_cover_url(&url) {
                            if out.cover_url.is_none() {
                                out.cover_url = Some(url);
                            }
                        } else if out.web_url.is_none() {
                            out.web_url = Some(url);
                        }
                        continue;
                    }
                    if out.app_id.is_none()
                        && trimmed.len() == 18
                        && trimmed.starts_with("wx")
                        && trimmed.as_bytes()[2..].iter().all(u8::is_ascii_hexdigit)
                    {
                        out.app_id = Some(trimmed.to_owned());
                    }
                }
            }
            if depth < 2 {
                scan_listen_submessage(raw, depth + 1, out);
            }
        }
    }
}

fn parse_listen_music_info(bytes: &[u8], out: &mut DecodedListenItem) -> bool {
    let Ok(fields) = wechat_protocol::protobuf::decode(bytes) else {
        return false;
    };
    if fields.is_empty() {
        return false;
    }
    let utf8 = |raw: &[u8], max: usize| -> Option<String> {
        let s = std::str::from_utf8(raw).ok()?.trim();
        (!s.is_empty() && s.len() <= max && !s.chars().any(char::is_control)).then(|| s.to_owned())
    };
    let mut matched = false;
    for field in fields {
        match (field.number, &field.value) {
            (1, wechat_protocol::protobuf::Value::Bytes(raw)) => {
                if let Some(s) = utf8(raw, 4096) {
                    out.title = out.title.take().or(Some(s));
                    matched = true;
                }
            }
            (2, wechat_protocol::protobuf::Value::Bytes(raw)) => {
                if let Some(s) = utf8(raw, 1024) {
                    out.author = out.author.take().or(Some(s));
                    matched = true;
                }
            }
            (3, wechat_protocol::protobuf::Value::Bytes(raw)) => {
                if let Some(url) = utf8(raw, 8192).and_then(|s| share_http_url(&s)) {
                    out.audio_url = out.audio_url.take().or(Some(url));
                    matched = true;
                }
            }
            (4, wechat_protocol::protobuf::Value::Bytes(raw)) => {
                if let Some(s) = utf8(raw, 128) {
                    out.app_id = out.app_id.take().or(Some(s));
                    matched = true;
                }
            }
            (5, wechat_protocol::protobuf::Value::Bytes(raw)) => {
                if let Some(url) = utf8(raw, 8192).and_then(|s| share_http_url(&s)) {
                    out.web_url = out.web_url.take().or(Some(url));
                    matched = true;
                }
            }
            (8, wechat_protocol::protobuf::Value::Bytes(raw)) => {
                if let Some(s) = utf8(raw, 1024) {
                    out.album = out.album.take().or(Some(s));
                    matched = true;
                }
            }
            (9, wechat_protocol::protobuf::Value::Bytes(raw)) => {
                if let Some(url) = utf8(raw, 8192).and_then(|s| share_http_url(&s)) {
                    out.cover_url = out.cover_url.take().or(Some(url));
                    matched = true;
                }
            }
            (15, wechat_protocol::protobuf::Value::Varint(v)) => {
                if let Ok(d) = u32::try_from(*v) {
                    if d > 0 && d <= 86_400_000 {
                        out.duration_ms =
                            out.duration_ms
                                .take()
                                .or(Some(if d < 10_000 { d * 1000 } else { d }));
                        matched = true;
                    }
                }
            }
            (17, wechat_protocol::protobuf::Value::Bytes(raw)) => {
                if let Some(s) = utf8(raw, 256) {
                    out.mid = out.mid.take().or(Some(s));
                    matched = true;
                }
            }
            (32, wechat_protocol::protobuf::Value::Bytes(raw)) => {
                if let Some(s) = utf8(raw, 4096) {
                    out.title = out.title.take().or(Some(s));
                    matched = true;
                }
            }
            _ => {}
        }
    }
    matched
}

fn decode_listen_item_base64(encoded: &str) -> Option<DecodedListenItem> {
    use base64::{engine::general_purpose, Engine as _};
    let clean: String = encoded.chars().filter(|c| !c.is_whitespace()).collect();
    if clean.is_empty() || clean.len() > 96 * 1024 {
        return None;
    }
    let try_decode_proto = |bytes: Vec<u8>| -> Option<Vec<wechat_protocol::protobuf::Field>> {
        if bytes.is_empty() || bytes.len() > 64 * 1024 {
            return None;
        }
        wechat_protocol::protobuf::decode(&bytes)
            .ok()
            .filter(|fields| !fields.is_empty())
    };
    let hex_candidate = (clean.len().is_multiple_of(2)
        && clean.bytes().all(|b| b.is_ascii_hexdigit()))
    .then(|| hex::decode(&clean).ok())
    .flatten();
    let fields = [
        hex_candidate,
        general_purpose::STANDARD.decode(&clean).ok(),
        general_purpose::STANDARD_NO_PAD.decode(&clean).ok(),
        general_purpose::URL_SAFE.decode(&clean).ok(),
        general_purpose::URL_SAFE_NO_PAD.decode(&clean).ok(),
    ]
    .into_iter()
    .flatten()
    .find_map(try_decode_proto)?;
    let mut out = DecodedListenItem::default();
    let utf8 = |raw: &[u8], max: usize| -> Option<String> {
        let s = std::str::from_utf8(raw).ok()?.trim();
        (!s.is_empty() && s.len() <= max && !s.chars().any(char::is_control)).then(|| s.to_owned())
    };
    for field in fields {
        match (field.number, &field.value) {
            (1, wechat_protocol::protobuf::Value::Bytes(raw)) => {
                out.listen_id = out.listen_id.or_else(|| utf8(raw, 256));
            }
            (13, wechat_protocol::protobuf::Value::Bytes(raw)) => {
                out.title = out.title.or_else(|| utf8(raw, 4096));
            }
            (14, wechat_protocol::protobuf::Value::Bytes(raw)) => {
                out.author = out.author.or_else(|| utf8(raw, 1024));
            }
            (15, wechat_protocol::protobuf::Value::Bytes(raw)) => {
                out.cover_url = out
                    .cover_url
                    .or_else(|| utf8(raw, 8192).and_then(|s| share_http_url(&s)));
            }
            (16, wechat_protocol::protobuf::Value::Varint(v)) => {
                if out.duration_ms.is_none() {
                    if let Ok(d) = u32::try_from(*v) {
                        if d > 0 && d <= 86_400_000 {
                            out.duration_ms = Some(if d < 10_000 { d * 1000 } else { d });
                        }
                    }
                }
            }
            (102 | 106, wechat_protocol::protobuf::Value::Bytes(raw)) => {
                if !parse_listen_music_info(raw, &mut out) || out.audio_url.is_none() {
                    scan_listen_submessage(raw, 1, &mut out);
                }
            }
            (101 | 103 | 104 | 105, wechat_protocol::protobuf::Value::Bytes(raw)) => {
                scan_listen_submessage(raw, 1, &mut out);
            }
            (_, wechat_protocol::protobuf::Value::Bytes(raw)) => {
                scan_listen_submessage(raw, 1, &mut out);
            }
            _ => {}
        }
    }
    Some(out)
}

pub(super) fn share(doc: &roxmltree::Document<'_>) -> Option<MomentShare> {
    let root = container(doc);
    if !matches!(root.tag_name().name(), "TimeLineObject" | "TimelineObject") {
        return None;
    }
    let content = unique_child(root, "ContentObject")?;
    let content_style = leaf(content, "contentStyle", 20).and_then(|s| s.parse::<u32>().ok());
    if matches!(content_style, Some(1 | 2 | 15)) {
        return None;
    }
    let first_media = first_media_node(content);
    let app_info_node = unique_child(root, "appInfo");
    let app_name = app_info_node
        .and_then(|n| leaf(n, "appName", 256))
        .or_else(|| leaf(root, "sourceNickName", 1024));
    let app_id = app_info_node.and_then(|n| leaf(n, "id", 128));
    let content_url = leaf(content, "contentUrl", 8192).or_else(|| leaf(content, "url", 8192));
    let base_web_url = content_url.as_deref().and_then(share_http_url);
    let media_cover_url = first_node_url(
        &[first_media, Some(content)],
        &["coverUrl", "thumbUrl", "thumb", "songalbumurl"],
    );

    let make = |kind: &str, title: String, source: String| -> MomentShare {
        MomentShare {
            kind: kind.into(),
            title,
            source,
            public_url: None,
            subtitle: None,
            album: None,
            web_url: None,
            audio_url: None,
            low_audio_url: None,
            cover_url: media_cover_url.clone(),
            app_name: app_name.clone(),
            app_id: app_id.clone(),
            duration_ms: None,
            content_style,
            item_id: None,
            mini_program_username: None,
            mini_program_page_path: None,
            mini_program_version: None,
        }
    };

    if let Some(finder) = unique_child(content, "finderFeed").filter(|&finder| {
        content_style == Some(28)
            || leaf(finder, "objectId", 256).is_some()
            || leaf(finder, "desc", 4096).is_some()
            || leaf(finder, "nickname", 1024).is_some()
            || first_media_node(finder).is_some()
    }) {
        let mut s = make(
            "channels",
            leaf(finder, "desc", 4096)
                .or_else(|| leaf(content, "title", 4096))
                .unwrap_or_default(),
            leaf(finder, "nickname", 1024).unwrap_or_default(),
        );
        s.cover_url = first_node_url(
            &[first_media_node(finder), Some(finder)],
            &["coverUrl", "thumbUrl", "avatar"],
        )
        .or(s.cover_url);
        s.item_id = leaf(finder, "objectId", 256);
        return Some(s);
    }
    if let Some(mega) = unique_child(content, "finderMegaVideo").filter(|&mega| {
        content_style == Some(36)
            || leaf(mega, "objectId", 256).is_some()
            || leaf(mega, "desc", 4096).is_some()
            || leaf(mega, "nickname", 1024).is_some()
            || first_media_node(mega).is_some()
    }) {
        let mut s = make(
            "channels_mega_video",
            leaf(mega, "desc", 4096)
                .or_else(|| leaf(content, "title", 4096))
                .unwrap_or_default(),
            leaf(mega, "nickname", 1024).unwrap_or_default(),
        );
        s.cover_url = first_node_url(
            &[first_media_node(mega), Some(mega)],
            &["coverUrl", "thumbUrl", "avatar"],
        )
        .or(s.cover_url);
        s.item_id = leaf(mega, "objectId", 256);
        s.web_url = base_web_url;
        return Some(s);
    }
    if let Some(live) = [
        unique_child(content, "finderLive"),
        unique_child(content, "finderLiveInvite"),
    ]
    .into_iter()
    .flatten()
    .find(|&n| {
        content_style == Some(34)
            || leaf(n, "liveId", 256).is_some()
            || leaf(n, "objectId", 256).is_some()
            || leaf(n, "nickname", 1024).is_some()
            || leaf(n, "desc", 4096).is_some()
    }) {
        let is_invite = live.tag_name().name() == "finderLiveInvite";
        let mut s = make(
            "channels_live",
            leaf(live, "desc", 4096)
                .or_else(|| leaf(content, "title", 4096))
                .unwrap_or_default(),
            leaf(live, "nickname", 1024).unwrap_or_default(),
        );
        if is_invite {
            s.subtitle = Some("直播邀请".into());
        }
        s.cover_url = first_node_url(
            &[Some(live), first_media],
            &["coverUrl", "headUrl", "thumbUrl"],
        )
        .or(s.cover_url);
        s.item_id = leaf(live, "liveId", 256).or_else(|| leaf(live, "objectId", 256));
        return Some(s);
    }
    if let Some(card) = [
        unique_child(content, "finderNameCard"),
        unique_child(content, "finderShareNameCard"),
    ]
    .into_iter()
    .flatten()
    .find(|&n| {
        content_style == Some(32)
            || leaf(n, "username", 256).is_some()
            || leaf(n, "nickname", 1024).is_some()
    }) {
        let mut s = make(
            "finder_card",
            leaf(card, "nickname", 1024)
                .or_else(|| leaf(content, "title", 4096))
                .unwrap_or_default(),
            "视频号名片".into(),
        );
        s.subtitle = leaf(card, "authJob", 512)
            .or_else(|| leaf(card, "signature", 1024))
            .or_else(|| leaf(content, "description", 1024));
        s.cover_url = first_node_url(&[Some(card)], &["avatar", "headUrl"]).or(s.cover_url);
        s.item_id = leaf(card, "username", 256);
        return Some(s);
    }
    if let Some(topic) = [
        unique_child(content, "finderTopic"),
        unique_child(content, "finderColumnCard"),
    ]
    .into_iter()
    .flatten()
    .find(|&n| {
        content_style == Some(33)
            || leaf(n, "topic", 1024).is_some()
            || leaf(n, "title", 1024).is_some()
            || leaf(n, "desc", 1024).is_some()
    }) {
        let mut s = make(
            "finder_topic",
            leaf(topic, "topic", 1024)
                .or_else(|| leaf(topic, "title", 1024))
                .or_else(|| leaf(content, "title", 4096))
                .unwrap_or_default(),
            "视频号话题".into(),
        );
        s.subtitle = leaf(topic, "desc", 1024).or_else(|| leaf(content, "description", 1024));
        s.cover_url = first_node_url(&[Some(topic)], &["iconUrl", "coverUrl"]).or(s.cover_url);
        s.web_url = base_web_url;
        return Some(s);
    }
    if let Some(shop) = [
        unique_child(content, "finderShopWindowShare"),
        unique_child(content, "finderProductShare"),
        unique_child(content, "finderOrderCenter"),
    ]
    .into_iter()
    .flatten()
    .find(|&n| {
        content_style == Some(35)
            || leaf(n, "productTitle", 1024).is_some()
            || leaf(n, "nickname", 1024).is_some()
            || leaf(n, "shopName", 512).is_some()
            || leaf(n, "desc", 1024).is_some()
    }) {
        let mut s = make(
            "finder_shop",
            leaf(shop, "productTitle", 1024)
                .or_else(|| leaf(shop, "nickname", 1024))
                .or_else(|| leaf(content, "title", 4096))
                .unwrap_or_default(),
            leaf(shop, "shopName", 512).unwrap_or_else(|| "视频号小店".into()),
        );
        s.subtitle = leaf(shop, "sellingPriceWording", 256)
            .or_else(|| leaf(shop, "desc", 1024))
            .or_else(|| leaf(content, "description", 1024));
        s.cover_url =
            first_node_url(&[Some(shop)], &["imgUrl", "coverUrl", "avatar"]).or(s.cover_url);
        s.web_url = base_web_url;
        return Some(s);
    }
    let music_info = unique_child(root, "musicInfo")
        .or_else(|| unique_child(root, "music_info"))
        .or_else(|| unique_child(content, "music_info"));
    let music_share = first_child(content, "musicShareItem");
    let music_info_populated = music_info.is_some_and(|m| {
        leaf(m, "title", 4096).is_some()
            || leaf(m, "song_title", 4096).is_some()
            || leaf(m, "song_name", 4096).is_some()
            || leaf(m, "singer", 1024).is_some()
            || leaf(m, "dataUrl", 8192).is_some()
            || leaf(m, "dataurl", 8192).is_some()
            || leaf(m, "music_data_url", 8192).is_some()
            || leaf(m, "webUrl", 8192).is_some()
            || leaf(m, "music_weburl", 8192).is_some()
            || leaf(m, "music_getlink_mid", 256).is_some()
    });
    let music_share_populated = music_share.is_some_and(|m| {
        leaf(m, "mid", 256).is_some()
            || leaf(m, "mvSingerName", 1024).is_some()
            || leaf(m, "mvAlbumName", 1024).is_some()
            || leaf(m, "mvCoverUrl", 8192).is_some()
            || leaf(m, "mvObjectId", 256).is_some()
            || leaf(m, "appIdForSourceDisplay", 128).is_some()
    });
    if !matches!(content_style, Some(47 | 48))
        && unique_child(content, "tingListenItem").is_none()
        && (matches!(content_style, Some(4 | 42)) || music_info_populated || music_share_populated)
    {
        let mut media_nodes = all_media_nodes(Some(content));
        media_nodes.extend(all_media_nodes(music_share));
        let title = music_info
            .and_then(|m| {
                leaf(m, "title", 4096)
                    .or_else(|| leaf(m, "song_title", 4096))
                    .or_else(|| leaf(m, "song_name", 4096))
            })
            .or_else(|| leaf(content, "title", 4096))
            .or_else(|| first_media.and_then(|m| leaf(m, "title", 4096)))
            .unwrap_or_default();
        let singer = music_share
            .and_then(|m| leaf(m, "mvSingerName", 1024))
            .or_else(|| music_info.and_then(|m| leaf(m, "singer", 1024)))
            .or_else(|| leaf(content, "description", 1024))
            .or_else(|| first_media.and_then(|m| leaf(m, "description", 1024)));
        let source = app_name
            .clone()
            .or_else(|| singer.clone())
            .unwrap_or_else(|| "音乐".into());
        let mut s = make("music", title, source);
        s.subtitle = singer;
        s.album = music_share.and_then(|m| leaf(m, "mvAlbumName", 1024));
        s.web_url = first_node_url(&[music_info], &["webUrl", "music_weburl"]).or(base_web_url);
        s.audio_url = first_node_url(&[music_info], &["dataUrl", "dataurl", "music_data_url"])
            .or_else(|| {
                first_media_tag_url(
                    &media_nodes,
                    &[
                        "url",
                        "dataUrl",
                        "dataurl",
                        "music_data_url",
                        "streamdataurl",
                    ],
                )
            })
            .or_else(|| first_node_url(&[Some(content)], &["dataurl", "music_data_url"]));
        s.low_audio_url = first_node_url(
            &[music_info, Some(content)],
            &["lowBandUrl", "lowBandDataUrl", "lowdataurl"],
        )
        .or_else(|| {
            first_media_tag_url(
                &media_nodes,
                &["lowBandUrl", "lowBandDataUrl", "lowdataurl"],
            )
        });
        s.cover_url = first_node_url(
            &[music_share, music_info, Some(content)],
            &[
                "mvCoverUrl",
                "songalbumurl",
                "album_url",
                "singer_pic",
                "coverUrl",
                "thumbUrl",
                "thumb",
            ],
        )
        .or_else(|| {
            first_media_tag_url(
                &media_nodes,
                &["songalbumurl", "album_url", "coverUrl", "thumbUrl", "thumb"],
            )
        })
        .or(s.cover_url);
        s.app_id = app_id
            .clone()
            .or_else(|| music_share.and_then(|m| leaf(m, "appIdForSourceDisplay", 128)))
            .or_else(|| {
                music_info
                    .and_then(|m| leaf(m, "appId", 128).or_else(|| leaf(m, "music_appid", 128)))
            });
        s.duration_ms = music_share
            .and_then(|m| leaf(m, "musicDuration", 16))
            .or_else(|| music_info.and_then(|m| leaf(m, "duration", 16)))
            .and_then(|v| v.parse::<u32>().ok())
            .filter(|v| *v > 0);
        s.item_id = music_share
            .and_then(|m| leaf(m, "mid", 256))
            .or_else(|| music_info.and_then(|m| leaf(m, "music_getlink_mid", 256)));
        return Some(s);
    }
    if let Some(ting) = unique_child(content, "tingListenItem").filter(|&ting| {
        content_style == Some(47)
            || leaf(ting, "listenId", 256).is_some()
            || leaf_multiline(ting, "listenItem", 96 * 1024).is_some()
            || unique_child(ting, "music_info").is_some_and(|m| {
                leaf(m, "music_data_url", 8192).is_some() || leaf(m, "song_name", 4096).is_some()
            })
    }) {
        let mut media_nodes = all_media_nodes(Some(content));
        media_nodes.extend(all_media_nodes(Some(ting)));
        let ting_music = unique_child(ting, "music_info");
        let decoded = leaf_multiline(ting, "listenItem", 96 * 1024)
            .and_then(|raw| decode_listen_item_base64(&raw))
            .unwrap_or_default();
        let title = leaf(content, "title", 4096)
            .or_else(|| first_media.and_then(|m| leaf(m, "title", 4096)))
            .or(decoded.title)
            .unwrap_or_default();
        let subtitle = leaf(content, "description", 1024)
            .or_else(|| first_media.and_then(|m| leaf(m, "description", 1024)))
            .or(decoded.author);
        let mut s = make(
            "ting_listen",
            title,
            app_name.clone().unwrap_or_else(|| "听一听".into()),
        );
        s.subtitle = subtitle;
        s.album = decoded.album;
        s.web_url = first_node_url(&[ting_music], &["music_weburl", "webUrl"])
            .or(base_web_url)
            .or(decoded.web_url);
        s.audio_url = first_node_url(&[ting_music], &["music_data_url", "dataUrl", "dataurl"])
            .or(decoded.audio_url)
            .or_else(|| {
                first_media_tag_url(
                    &media_nodes,
                    &["dataUrl", "dataurl", "music_data_url", "streamdataurl"],
                )
            })
            .or_else(|| {
                first_media_tag_url(&media_nodes, &["url"]).filter(|u| !looks_like_cover_url(u))
            });
        s.low_audio_url = first_media_tag_url(
            &media_nodes,
            &["lowBandUrl", "lowBandDataUrl", "lowdataurl"],
        )
        .or(decoded.low_audio_url);
        s.cover_url = first_node_url(
            &[ting_music, Some(content)],
            &["album_url", "songalbumurl", "coverUrl", "thumbUrl", "thumb"],
        )
        .or_else(|| {
            first_media_tag_url(
                &media_nodes,
                &["coverUrl", "thumbUrl", "thumb", "songalbumurl"],
            )
        })
        .or(decoded.cover_url)
        .or(s.cover_url);
        s.app_id = s.app_id.or(decoded.app_id);
        s.duration_ms = decoded.duration_ms;
        s.item_id = leaf(ting, "listenId", 256)
            .or(decoded.listen_id)
            .or(decoded.mid);
        return Some(s);
    }
    if let Some(ting_cat) = unique_child(content, "tingCategoryItem").filter(|&ting_cat| {
        content_style == Some(48)
            || leaf(ting_cat, "categoryId", 256).is_some()
            || leaf_multiline(ting_cat, "categoryItem", 96 * 1024).is_some()
    }) {
        let mut s = make(
            "ting_category",
            leaf(content, "title", 4096).unwrap_or_default(),
            app_name.clone().unwrap_or_else(|| "听一听歌单".into()),
        );
        s.subtitle = leaf(content, "description", 1024);
        s.web_url = base_web_url;
        s.item_id = leaf(ting_cat, "categoryId", 256);
        return Some(s);
    }
    if let Some(note) = unique_child(content, "noteinfo").filter(|&note| {
        content_style == Some(26)
            || leaf(note, "noteauthor", 256).is_some()
            || unique_child(note, "datalist")
                .and_then(|dl| unique_child(dl, "dataitem"))
                .is_some()
    }) {
        let mut s = make(
            "note",
            leaf(content, "title", 4096).unwrap_or_else(|| "微信笔记".into()),
            leaf(note, "noteauthor", 256).unwrap_or_else(|| "微信笔记".into()),
        );
        s.subtitle = leaf(content, "description", 1024).or_else(|| {
            unique_child(note, "datalist")
                .and_then(|dl| unique_child(dl, "dataitem"))
                .and_then(|item| leaf(item, "datadesc", 1024))
        });
        s.web_url = base_web_url;
        return Some(s);
    }
    if let Some(chat) = unique_child(content, "chatbothistory").filter(|&chat| {
        content_style == Some(50)
            || leaf(chat, "summary", 2048).is_some()
            || leaf(chat, "fileid", 256).is_some()
    }) {
        let mut s = make(
            "chat_history",
            leaf(content, "title", 4096).unwrap_or_else(|| "聊天记录".into()),
            app_name.clone().unwrap_or_else(|| "AI 问答".into()),
        );
        s.subtitle = leaf(chat, "summary", 2048).or_else(|| leaf(content, "description", 1024));
        return Some(s);
    }
    if let Some(stream) = unique_child(content, "streamvideo").filter(|&stream| {
        first_node_url(&[Some(stream)], &["streamvideourl", "streamvideoweburl"]).is_some()
            || leaf(stream, "streamvideotitle", 4096).is_some()
    }) {
        let mut s = make(
            "stream_video",
            leaf(stream, "streamvideotitle", 4096)
                .or_else(|| leaf(content, "title", 4096))
                .unwrap_or_else(|| "视频分享".into()),
            app_name.clone().unwrap_or_else(|| "视频分享".into()),
        );
        s.subtitle =
            leaf(stream, "streamvideowording", 1024).or_else(|| leaf(content, "description", 1024));
        s.cover_url = first_node_url(&[Some(stream)], &["streamvideothumburl"]).or(s.cover_url);
        s.web_url = first_node_url(&[Some(stream)], &["streamvideoweburl"]).or(base_web_url);
        s.audio_url = first_node_url(&[Some(stream)], &["streamvideourl"]);
        return Some(s);
    }
    if let Some(weapp) = unique_child(root, "weappInfo").filter(|&weapp| {
        matches!(content_style, Some(30) | None)
            && (content_style == Some(30)
                || leaf(weapp, "appUserName", 256).is_some()
                || leaf(weapp, "pagePath", 512).is_some())
    }) {
        let app_user = leaf(weapp, "appUserName", 256);
        let page_path = leaf(weapp, "pagePath", 512);
        let version = leaf(weapp, "version", 32).and_then(|v| v.parse::<u32>().ok());
        let mut s = make(
            "mini_program",
            leaf(content, "title", 4096).unwrap_or_default(),
            app_name
                .clone()
                .or_else(|| app_user.clone())
                .unwrap_or_default(),
        );
        s.subtitle = leaf(content, "description", 1024).or_else(|| page_path.clone());
        s.web_url = base_web_url;
        s.app_id = leaf(weapp, "appId", 128).or_else(|| app_user.clone());
        s.mini_program_username = app_user;
        s.mini_program_page_path = page_path;
        s.mini_program_version = version;
        return Some(s);
    }
    if let Some(lite) = unique_child(root, "liteApp").filter(|&lite| {
        matches!(content_style, Some(41) | None)
            && (content_style == Some(41)
                || leaf(lite, "appId", 128).is_some()
                || leaf(lite, "liteAppId", 128).is_some()
                || leaf(lite, "path", 512).is_some())
    }) {
        let mut s = make(
            "lite_app",
            leaf(content, "title", 4096).unwrap_or_default(),
            app_name.clone().unwrap_or_default(),
        );
        s.subtitle = leaf(content, "description", 1024).or_else(|| leaf(lite, "path", 512));
        s.web_url = base_web_url;
        s.app_id = leaf(lite, "appId", 128).or_else(|| leaf(lite, "liteAppId", 128));
        return Some(s);
    }
    let has_reader_share = unique_child(content, "mmreadershare").is_some_and(|r| {
        leaf(r, "srcusername", 256).is_some()
            || leaf(r, "pubtime", 64).is_some_and(|v| v != "0")
            || leaf(r, "cover", 8192).is_some()
            || leaf(r, "itemshowtype", 16).is_some_and(|v| v != "0")
    });
    let public_url = content_url.as_deref().and_then(public_article);
    let title = leaf(content, "title", 4096)
        .or_else(|| first_media.and_then(|n| leaf(n, "title", 4096)))
        .unwrap_or_default();
    let subtitle = leaf(content, "description", 1024)
        .or_else(|| first_media.and_then(|n| leaf(n, "description", 1024)));
    let source = leaf(root, "sourceNickName", 1024)
        .or_else(|| leaf(root, "publicPhotoAccountNickName", 1024))
        .or_else(|| app_name.clone())
        .unwrap_or_default();

    let kind = if public_url.is_some() || has_reader_share {
        "article"
    } else if content_style == Some(3) {
        "link"
    } else if content_style == Some(5) && (base_web_url.is_some() || !title.is_empty()) {
        "stream_video"
    } else if matches!(content_style, Some(10 | 23)) {
        "sticker_pack"
    } else if content_style == Some(17) {
        "coupon"
    } else if content_style == Some(31) {
        "game"
    } else {
        let style = content_style.filter(|s| !matches!(*s, 0 | 1 | 2 | 15))?;
        if title.is_empty() && subtitle.is_none() && base_web_url.is_none() {
            return None;
        }
        let _ = style;
        "app_share"
    };

    let mut s = make(kind, title, source);
    s.public_url = public_url;
    s.web_url = base_web_url;
    s.subtitle = subtitle;
    Some(s)
}

// Some shared content puts its own mediaList one envelope below ContentObject.
// Admit exactly one list at depth one or two; never descend into quoted posts.
fn media_list<'a, 'input>(
    content: roxmltree::Node<'a, 'input>,
) -> Option<roxmltree::Node<'a, 'input>> {
    let mut lists = content.children().filter(|n| n.is_element()).flat_map(|n| {
        let direct = n.has_tag_name("mediaList").then_some(n);
        let nested = n.children().filter(move |v| {
            !n.has_tag_name("quote") && !n.has_tag_name("refer") && v.has_tag_name("mediaList")
        });
        direct
            .into_iter()
            .chain(nested)
            .filter(|list| list.children().any(|v| v.has_tag_name("media")))
    });
    match (lists.next(), lists.next()) {
        (Some(list), None) => Some(list),
        _ => None,
    }
}

fn container<'a, 'input>(doc: &'a roxmltree::Document<'input>) -> roxmltree::Node<'a, 'input> {
    let root = doc.root_element();
    if root.has_tag_name("TimeLineObject") || root.has_tag_name("TimelineObject") {
        return root;
    }
    // A single explicit timeline envelope is allowed; never pick one of several
    // quoted objects, nor reinterpret a quote as the outer post.
    let mut candidates = doc.descendants().filter(|n| {
        (n.has_tag_name("TimeLineObject") || n.has_tag_name("TimelineObject"))
            && !n
                .ancestors()
                .any(|a| a.has_tag_name("quote") || a.has_tag_name("refer"))
    });
    match (candidates.next(), candidates.next()) {
        (Some(node), None) => node,
        _ => root,
    }
}

pub(super) fn layout(doc: &roxmltree::Document<'_>) -> String {
    let node = doc
        .descendants()
        .find(|n| n.has_tag_name("media"))
        .unwrap_or(doc.root_element());
    let known = [
        "TimeLineObject",
        "TimelineObject",
        "ContentObject",
        "mediaList",
        "media",
        "msg",
        "objectDesc",
        "quote",
        "refer",
    ];
    let mut names = node
        .ancestors()
        .filter(|n| n.is_element())
        .take(10)
        .map(|n| {
            known
                .iter()
                .find(|name| n.has_tag_name(**name))
                .copied()
                .unwrap_or("other")
        })
        .collect::<Vec<_>>();
    names.reverse();
    format!("XML:{}", names.join("/"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn moments_comparison_hosts_are_exact_and_dimensions_are_bounded() {
        for host in ["szzjwxsns.video.qq.com", "mmsns.c2c.wechat.com"] {
            assert!(media_url(&format!("https://{host}/synthetic")).is_ok());
            for bad in [
                format!("{host}.evil.invalid"),
                format!("evil.{host}"),
                format!("user@{host}"),
                format!("{host}:444"),
            ] {
                assert!(media_url(&format!("https://{bad}/synthetic")).is_err());
            }
        }
        let xml = r#"<TimeLineObject><ContentObject><mediaList><media><type>6</type><url>https://szzjwxsns.video.qq.com/fixture</url><size width="1080.000" height="1440.000"/></media></mediaList></ContentObject></TimeLineObject>"#;
        let doc = roxmltree::Document::parse(xml).unwrap();
        let media = parse(&doc);
        assert_eq!((media[0].width, media[0].height), (Some(1080), Some(1440)));
        assert!(media[0].original_available);
        for value in ["NaN", "inf", "-1", "0", "32769", "1e100"] {
            let xml = format!(r#"<media><size width="{value}" height="1080"/></media>"#);
            assert_eq!(
                dimension(
                    roxmltree::Document::parse(&xml).unwrap().root_element(),
                    "width"
                ),
                None
            );
        }
    }

    #[test]
    fn moments_article_and_channels_cards_keep_title_source_and_public_target_separate_from_cover()
    {
        let xml = r#"<TimeLineObject><sourceNickName>合成公众号</sourceNickName><ContentObject><contentStyle>3</contentStyle><title>合成文章标题</title><contentUrl><![CDATA[http://mp.weixin.qq.com/s/fixture?sn=public-signature]]></contentUrl><mediaList><media><type>2</type><url>https://mmsns.c2c.wechat.com/cover?token=private-cdn</url></media></mediaList></ContentObject></TimeLineObject>"#;
        let doc = roxmltree::Document::parse(xml).unwrap();
        let card = share(&doc).unwrap();
        assert_eq!(card.kind, "article");
        assert_eq!(card.title, "合成文章标题");
        assert_eq!(card.source, "合成公众号");
        assert_eq!(
            card.public_url.as_deref(),
            Some("https://mp.weixin.qq.com/s/fixture?sn=public-signature")
        );
        assert!(!serde_json::to_string(&card)
            .unwrap()
            .contains("private-cdn"));
        assert!(parse(&doc)[0].original_available); // Cover remains a distinct media slot.
        let xml = r#"<TimeLineObject><ContentObject><finderFeed><nickname>合成频道作者</nickname><desc>合成视频标题</desc><url>https://invalid.test/not-playback</url></finderFeed></ContentObject></TimeLineObject>"#;
        let card = share(&roxmltree::Document::parse(xml).unwrap()).unwrap();
        assert_eq!(card.kind, "channels");
        assert_eq!(card.source, "合成频道作者");
        assert_eq!(card.title, "合成视频标题");
        assert!(card.public_url.is_none());
    }

    #[test]
    fn moments_card_target_never_publishes_credential_or_quoted_locators() {
        for value in [
            "https://mp.weixin.qq.com.evil.invalid/s/fixture",
            "https://user@mp.weixin.qq.com/s/fixture",
            "https://mp.weixin.qq.com:444/s/fixture",
            "file:///tmp/fixture",
            "https://127.0.0.1/s/fixture",
        ] {
            assert!(
                public_article(value).is_none(),
                "must reject synthetic locator"
            );
        }
        assert_eq!(public_article("https://mp.weixin.qq.com/s/fixture?pass_ticket=private&access_token=private&sn=public#rd").as_deref(), Some("https://mp.weixin.qq.com/s/fixture?sn=public"));
        let doc = roxmltree::Document::parse("<msg><quote><TimeLineObject><ContentObject><title>quoted</title><contentStyle>3</contentStyle></ContentObject></TimeLineObject></quote></msg>").unwrap();
        assert!(share(&doc).is_none());
        let doc = roxmltree::Document::parse("<TimeLineObject><ContentObject><title>first</title><title>second</title><contentStyle>3</contentStyle></ContentObject></TimeLineObject>").unwrap();
        assert_eq!(share(&doc).unwrap().title, "");
    }

    #[test]
    fn moments_media_address_guard_keeps_signed_query_and_refuses_redirect_surfaces() {
        assert_eq!(
            media_url("http://mmsns.qpic.cn/mmsns/fixture/0?token=a%2Fb&x=1")
                .unwrap()
                .as_str(),
            "https://mmsns.qpic.cn/mmsns/fixture/0?token=a%2Fb&x=1"
        );
        for value in [
            "https://mmsns.qpic.cn.evil.invalid/x",
            "https://127.0.0.1/x",
            "file:///tmp/x",
            "https://user@mmsns.qpic.cn/x",
            "https://mmsns.qpic.cn:444/x",
            "https://mmsns.qpic.cn/x#fragment",
            "http://mmsns.qpic.cn:443/x",
            "https://mmsns.qpic.cn/x\n",
        ] {
            assert!(media_url(value).is_err());
        }
    }
    #[test]
    fn moments_media_xml_binds_index_preserves_two_sources_and_omits_private_locators() {
        let xml = r#"<TimeLineObject><ContentObject><mediaList><media><type>2</type><url><![CDATA[http://mmsns.qpic.cn/mmsns/original/0?token=private]]></url><thumb>https://shmmsns.qpic.cn/mmsns/preview/150?a=1&amp;b=2</thumb></media><media><type>6</type><url>https://wxsnsdy.wxs.qq.com/fixture.mp4</url></media></mediaList></ContentObject></TimeLineObject>"#;
        let doc = roxmltree::Document::parse(xml).unwrap();
        let media = parse(&doc);
        assert_eq!(media.len(), 2);
        assert_eq!(media[0].index, 0);
        assert_eq!(media[1].media_type, Some(6));
        assert!(media[0].video_range_source().is_none());
        assert_eq!(
            media[1]
                .video_range_source()
                .unwrap()
                .request()
                .unwrap()
                .0
                .as_str(),
            media[1].source(false).unwrap()
        );
        assert!(media[0].source(false).unwrap().contains("token=private"));
        assert!(media[0].source(true).unwrap().ends_with("?a=1&b=2"));
        let view = serde_json::to_string(&media).unwrap();
        assert!(
            view.contains("qpic.cn")
                && !view.contains("token")
                && !view.contains("https://")
                && !view.contains("/mmsns/")
        );
        assert!(view.contains("preview_available"));
    }
    #[test]
    fn moments_media_xml_does_not_admit_nested_quotes_or_unapproved_sources() {
        let doc=roxmltree::Document::parse("<TimeLineObject><quote><ContentObject><mediaList><media><url>https://mmsns.qpic.cn/x</url></media></mediaList></ContentObject></quote></TimeLineObject>").unwrap();
        assert!(parse(&doc).is_empty());
        let doc=roxmltree::Document::parse("<TimeLineObject><ContentObject><mediaList><media><url>https://private.invalid/secret</url></media></mediaList></ContentObject></TimeLineObject>").unwrap();
        let media = parse(&doc);
        assert_eq!(media.len(), 1);
        assert!(!media[0].original_available);
        assert!(media[0].source(false).is_none());
    }
    #[test]
    fn moments_media_single_timeline_envelope_is_supported_without_quote_selection() {
        let doc=roxmltree::Document::parse("<msg><TimelineObject><ContentObject><mediaList><media><url>https://mmsns.qpic.cn/mmsns/fixture/0</url></media></mediaList></ContentObject></TimelineObject></msg>").unwrap();
        assert_eq!(parse(&doc).len(), 1);
        let doc=roxmltree::Document::parse("<msg><quote><TimelineObject><ContentObject><mediaList><media><url>https://mmsns.qpic.cn/mmsns/fixture/0</url></media></mediaList></ContentObject></TimelineObject></quote></msg>").unwrap();
        assert!(parse(&doc).is_empty());
        assert_eq!(
            layout(&doc),
            "XML:msg/quote/TimelineObject/ContentObject/mediaList/media"
        );
    }
    #[test]
    fn moments_media_diagnostics_retain_only_domains_and_known_layout_tags() {
        let doc=roxmltree::Document::parse("<private_tag><ContentObject><mediaList><media><url>https://cdn.example.invalid/private/account?token=secret</url></media></mediaList></ContentObject></private_tag>").unwrap();
        let media = parse(&doc);
        assert_eq!(media[0].source_hosts, ["cdn.example.invalid"]);
        assert_eq!(
            media[0].unavailable_reason.as_deref(),
            Some("host_or_address_rejected")
        );
        let view = serde_json::to_string(&media).unwrap();
        for secret in ["secret", "/private/", "token", "private_tag"] {
            assert!(!view.contains(secret));
        }
        assert_eq!(layout(&doc), "XML:other/ContentObject/mediaList/media");
        assert!(media[0].source(false).is_none());
    }
    #[test]
    fn moments_media_single_nested_list_rejects_quotes_and_ambiguity() {
        for wrapper in ["sharedContent", "musicInfo"] {
            let xml = format!("<TimeLineObject><ContentObject><{wrapper}><mediaList><media><url>https://mmsns.qpic.cn/fixture</url></media></mediaList></{wrapper}></ContentObject></TimeLineObject>");
            assert_eq!(parse(&roxmltree::Document::parse(&xml).unwrap()).len(), 1);
        }
        for inner in [
            "<quote><mediaList><media/></mediaList></quote>",
            "<refer><mediaList><media/></mediaList></refer>",
            "<a><b><mediaList><media/></mediaList></b></a>",
            "<a><mediaList><media/></mediaList></a><b><mediaList><media/></mediaList></b>",
            "<mediaList><media/></mediaList><b><mediaList><media/></mediaList></b>",
        ] {
            let xml =
                format!("<TimeLineObject><ContentObject>{inner}</ContentObject></TimeLineObject>");
            assert!(parse(&roxmltree::Document::parse(&xml).unwrap()).is_empty());
        }
    }
    #[test]
    fn moments_media_admits_exact_regional_video_host_only() {
        assert!(media_url(
            "http://shzjwxsns.video.qq.com/102/fixture?encfilekey=synthetic&token=a%2Fb"
        )
        .is_ok());
        for host in [
            "shzjwxsns.video.qq.com.evil.invalid",
            "evil.shzjwxsns.video.qq.com",
        ] {
            assert!(media_url(&format!("https://{host}/fixture")).is_err());
        }
    }
    #[test]
    fn moments_video_cover_admits_official_video_thumb_hosts() {
        for host in [
            "vweixinthumb.tc.qq.com",
            "wxsnsdythumb.wxs.qq.com",
            "wxappthumb.tc.qq.com",
            "finder.video.qq.com",
            "findermp.video.qq.com",
            "szwbwxsns.video.qq.com",
            "mmbiz.qpic.cn",
        ] {
            assert!(
                media_url(&format!("http://{host}/150/fixture")).is_ok(),
                "expected host {host} to be admitted"
            );
        }
        let xml = r#"<TimeLineObject><ContentObject><mediaList><media><type>6</type><url key="123" enc_idx="1">http://shwbwxsns.video.qq.com/102/v</url><thumb key="123" enc_idx="1">http://vweixinthumb.tc.qq.com/150/t</thumb></media></mediaList></ContentObject></TimeLineObject>"#;
        let doc = roxmltree::Document::parse(xml).unwrap();
        let media = parse(&doc);
        assert_eq!(media.len(), 1);
        assert!(media[0].preview_available);
        assert!(media[0].original_available);
        let thumb_src = media[0].video_thumb_source().unwrap();
        assert_eq!(thumb_src.kind, SnsMediaKind::Image);
        assert!(thumb_src.url.starts_with("http://vweixinthumb.tc.qq.com/"));
        assert!(thumb_src
            .request()
            .unwrap()
            .0
            .as_str()
            .starts_with("https://vweixinthumb.tc.qq.com/"));
        assert!(media[0]
            .material(true)
            .unwrap()
            .url()
            .starts_with("https://vweixinthumb.tc.qq.com/"));
        let video_src = media[0].video_range_source().unwrap();
        assert!(video_src.url.starts_with("http://shwbwxsns.video.qq.com/"));
        assert!(video_src
            .request()
            .unwrap()
            .0
            .as_str()
            .starts_with("https://shwbwxsns.video.qq.com/"));
    }
    #[test]
    fn moments_sns_source_query_uses_attributes_and_keeps_separate_preview_key() {
        let xml = r#"<TimeLineObject><ContentObject><mediaList><media><type>2</type><url key="99" enc_idx="3" token="private-original-token">http://shmmsns.qpic.cn/mmsns/fixture/0?keep=%2F</url><thumb key="42" enc_idx="2" token="a+/=">http://shmmsns.qpic.cn/mmsns/fixture/150?keep=%2F</thumb></media></mediaList></ContentObject></TimeLineObject>"#;
        let doc = roxmltree::Document::parse(xml).unwrap();
        let media = parse(&doc);
        assert_eq!(
            media[0].source(true).unwrap(),
            "https://shmmsns.qpic.cn/mmsns/fixture/150?keep=%2F&idx=2&token=a%2B%2F%3D"
        );
        assert_eq!(media[0].material(true).unwrap().key.as_deref(), Some(&42));
        assert_eq!(media[0].material(false).unwrap().key.as_deref(), Some(&99));
        let view = serde_json::to_string(&media).unwrap();
        for secret in [
            "a+/=",
            "private-original-token",
            "enc_idx",
            "keep",
            "token",
            "/mmsns/",
        ] {
            assert!(!view.contains(secret));
        }
    }
    #[test]
    fn moments_video_uses_upstream_tokenless_key_but_thumb_is_image() {
        for idx in [0, 2] {
            let xml = format!(
                r#"<TimeLineObject><ContentObject><mediaList><media><type>6</type><url key="123" enc_idx="{idx}">https://mmsns.qpic.cn/v</url><thumb key="123" enc_idx="{idx}">https://mmsns.qpic.cn/t</thumb></media></mediaList></ContentObject></TimeLineObject>"#
            );
            let doc = roxmltree::Document::parse(&xml).unwrap();
            let media = parse(&doc);
            let (url, key) = media[0].video_range_source().unwrap().request().unwrap();
            assert_eq!(url.as_str(), media[0].source(false).unwrap());
            assert_eq!(key, 123);
            let mut bytes = [7; 16];
            let mut expected = bytes;
            wechat_protocol::moments::SnsEncryption::Whole
                .decrypt(&mut expected, 123)
                .unwrap();
            media[0]
                .material(false)
                .unwrap()
                .decode(&mut bytes, true, None)
                .unwrap();
            assert_eq!(bytes, expected);
            assert!(media[0]
                .material(true)
                .unwrap()
                .decode(&mut bytes, true, None)
                .is_err());
        }
    }

    #[test]
    fn moments_sns_source_conditions_conflicts_and_explicit_zero_key() {
        for (attributes, expected, key) in [
            (
                "key='7' enc_idx='2'",
                "https://mmsns.qpic.cn/x?idx=2",
                Some(0),
            ),
            (
                "key='0' enc_idx='2' token='secret'",
                "https://mmsns.qpic.cn/x",
                None,
            ),
            (
                "key='7' enc_idx='0' token='secret'",
                "https://mmsns.qpic.cn/x",
                Some(0),
            ),
            (
                "key='7' enc_idx='-1' token='secret'",
                "https://mmsns.qpic.cn/x?idx=-1&token=secret",
                Some(7),
            ),
        ] {
            let xml = format!("<url {attributes}>http://mmsns.qpic.cn/x</url>");
            let doc = roxmltree::Document::parse(&xml).unwrap();
            let source =
                source_material(doc.root_element(), doc.root_element().text().unwrap(), None)
                    .unwrap();
            assert_eq!(source.url(), expected);
            assert_eq!(source.key.as_deref().copied(), key);
        }
        for raw in [
            "https://mmsns.qpic.cn/x?idx=3",
            "https://mmsns.qpic.cn/x?token=wrong",
            "https://mmsns.qpic.cn/x?idx=2&idx=2",
        ] {
            let doc =
                roxmltree::Document::parse("<url key='7' enc_idx='2' token='secret'/>").unwrap();
            assert!(source_material(doc.root_element(), raw, None).is_err());
        }
        let doc = roxmltree::Document::parse("<url key='7' enc_idx='2' token='secret'/>").unwrap();
        let raw = "https://mmsns.qpic.cn/x?idx=2&token=secret";
        assert_eq!(
            source_material(doc.root_element(), raw, None)
                .unwrap()
                .url(),
            raw
        );
        let zero = source_material(doc.root_element(), "https://mmsns.qpic.cn/x", Some(0)).unwrap();
        assert_eq!(zero.key.as_deref(), Some(&0));
    }
    #[test]
    fn moments_sns_decode_matches_independent_stream_vector_and_checks_range() {
        // Seed-one vector is shared with the independently recorded codec fixture.
        let hex = "e19ed5d2ca98af2da7a18d07cab39b52a0ab0232d180af1472b36dcf1af5e46feec16938b4f998bf9670cac455266b7798fbb5a446e47c37d55717c8e4901d40";
        let stream: Vec<u8> = hex
            .as_bytes()
            .as_chunks::<2>()
            .0
            .iter()
            .map(|v| u8::from_str_radix(std::str::from_utf8(v).unwrap(), 16).unwrap())
            .collect();
        let doc = roxmltree::Document::parse("<url key='1' enc_idx='2' token='fixture'/>").unwrap();
        let source = source_material(doc.root_element(), "https://mmsns.qpic.cn/x", None).unwrap();
        let plain = vec![0x52; 80];
        let mut encrypted = plain.clone();
        for (b, k) in encrypted.iter_mut().zip(&stream) {
            *b ^= k;
        }
        source.decode(&mut encrypted, false, Some(64)).unwrap();
        assert_eq!(encrypted, plain);
        let mut full = stream.clone();
        source.decode(&mut full, true, None).unwrap();
        assert_eq!(full, vec![0; 64]);
        assert!(source.decode(&mut full, true, Some(1)).is_err());
        assert!(source.decode(&mut full, false, Some(0)).is_err());
        assert!(source.decode(&mut full, false, Some(65)).is_err());
        let missing = source_material(doc.root_element(), "https://mmsns.qpic.cn/x", None).unwrap();
        let missing = MomentMediaSource {
            key: None,
            ..missing
        };
        assert!(missing.decode(&mut full, true, None).is_err());
    }
    #[test]
    fn moments_nested_finder_resolves_identity_not_card_playback_url() {
        let xml = r#"<TimeLineObject><ContentObject><mediaList/><finderFeed><objectId>18446744073709551000</objectId><feedType>4</feedType><mediaCount>1</mediaCount><objectNonceId>12345678901234567890_0_private</objectNonceId><mediaList><media><mediaType>4</mediaType><url>https://wxapp.tc.qq.com/untrusted-card</url><thumbUrl>https://mmsns.qpic.cn/fixture-cover</thumbUrl></media></mediaList></finderFeed></ContentObject></TimeLineObject>"#;
        let doc = roxmltree::Document::parse(xml).unwrap();
        let media = parse(&doc);
        assert_eq!(media.len(), 1);
        assert!(media[0].original_available && media[0].preview_available);
        assert_eq!(media[0].media_type, Some(6));
        assert_eq!(
            media[0].channels_post().unwrap().object_id,
            18446744073709551000
        );
        assert_eq!(
            media[0].source(false).unwrap(),
            "https://mmsns.qpic.cn/fixture-cover"
        );
        let view = serde_json::to_string(&media).unwrap();
        for value in [
            "untrusted-card",
            "private",
            "objectNonceId",
            "18446744073709551000",
        ] {
            assert!(!view.contains(value));
        }
    }
}
