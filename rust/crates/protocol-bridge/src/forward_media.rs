//! Rebuild an individual record entry from its saved sync packet. Do not put
//! the packet, account tokens, TP routes or arbitrary XML in the new record.
use crate::{attachments::DownloadPlan, pictures::Variant, videos::CopyKind};
use anyhow::{ensure, Context, Result};
use base64::{engine::general_purpose::STANDARD, Engine};
use serde::Deserialize;
use std::fmt::Write;
use wechat_protocol::{forward::RecordDataItem, media::MediaDescriptor, wire};

#[derive(Deserialize, Debug)]
#[serde(rename_all = "snake_case")]
enum Kind {
    Photo,
    Video,
    File,
    Sticker,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Media {
    kind: Kind,
    packet: String,
    name: Option<String>,
    digest: Option<String>,
}
impl std::fmt::Debug for Media {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("SavedMedia")
            .field("kind", &self.kind)
            .finish_non_exhaustive()
    }
}

/// Authenticated download material never enters RecordDataItem or the FFI.
pub(crate) struct CopyPlan {
    pub data: wechat_protocol::media::TpMediaDescriptor,
    pub thumb: Option<wechat_protocol::media::TpMediaDescriptor>,
}

fn copyable(plan: Option<DownloadPlan>, now: u64) -> Option<wechat_protocol::media::TpMediaDescriptor> {
    use wechat_protocol::media::MAX_NATIVE_UPLOAD_BYTES;
    let DownloadPlan::Tp(desc) = plan? else { return None; };
    (desc.expires_at.is_none_or(|t| t > now)
        && desc.expected_bytes.is_none_or(|size| size > 0 && size <= MAX_NATIVE_UPLOAD_BYTES as u64))
        .then_some(desc)
}

impl CopyPlan {
    pub(crate) async fn transfer(
        self, item: &mut RecordDataItem, destination: &str,
        transport: &wechat_protocol::transport::ProtocolTransport,
        cdn: &crate::native_transport::BoundCdn,
        check: &impl Fn() -> Result<()>,
    ) -> Result<()> {
        use wechat_protocol::media::{fetch_tp_media_async, MediaQuality, PreparedUpload, MAX_NATIVE_UPLOAD_BYTES};
        let clock = transport.clock.as_ref();
        for (thumb, source) in [(false, Some(self.data)), (true, self.thumb)] {
            let Some(source) = source else { continue };
            check()?;
            let raw = fetch_tp_media_async(&source, transport.http.as_ref(), clock, |position, total| {
                check()?;
                ensure!(position <= MAX_NATIVE_UPLOAD_BYTES as u64 + 16 &&
                    total.is_none_or(|n| n <= MAX_NATIVE_UPLOAD_BYTES as u64 + 16), "record object too large");
                Ok(())
            }).await?;
            check()?;
            let bytes = zeroize::Zeroizing::new(raw.bytes);
            ensure!(!bytes.is_empty() && bytes.len() <= MAX_NATIVE_UPLOAD_BYTES
                && raw.advertised_size_matches != Some(false), "invalid record media");
            let (quality, name) = match (thumb, item.datatype) {
                (true, _) | (false, 2) => {
                    ensure!(image::guess_format(&bytes).is_ok() || bytes.starts_with(b"wxgf"), "not a picture");
                    (MediaQuality::Original, if thumb { "thumb.jpg" } else { "photo.jpg" })
                }
                (false, 4) => {
                    ensure!(wechat_media::inspect_video_container(&bytes).ok() == Some("video/mp4"), "not mp4");
                    (MediaQuality::Video, "video.mp4")
                }
                (false, 8) => (MediaQuality::File, item.data_title.as_deref().context("missing file name")?),
                _ => anyhow::bail!("invalid reupload kind"),
            };
            let upload = PreparedUpload::prepare(&bytes, quality, name, destination)?;
            drop(bytes);
            check()?;
            let result = cdn.upload_with_progress_async(&upload, cdn.http.as_ref(), clock, |_, _| check()).await?;
            check()?;
            ensure!(result.plaintext_bytes == upload.plaintext_bytes && result.md5 == upload.md5
                && result.sha256 == upload.sha256 && result.descriptor.aes_key == upload.aes_key
                && !result.descriptor.file_id.is_empty(), "mismatched upload receipt");
            let mut descriptor = result.descriptor;
            descriptor.expected_bytes = Some(u64::from(result.plaintext_bytes));
            descriptor.expected_md5 = Some(result.md5);
            set_object(item, descriptor, thumb);
        }
        Ok(())
    }
}

fn shareable(plan: Option<DownloadPlan>, now: u64) -> Option<MediaDescriptor> {
    match plan? {
        DownloadPlan::Cdn(d)
            if d.expires_at.is_none_or(|until| until > now)
                && !d.file_id.is_empty()
                && d.file_id
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b"_-+=.".contains(&b))
                && d.aes_key.len() == 16 =>
        {
            Some(d)
        }
        _ => None,
    }
}

fn set_object(item: &mut RecordDataItem, desc: MediaDescriptor, thumb: bool) {
    let mut key = String::with_capacity(32);
    for b in &desc.aes_key {
        write!(key, "{b:02x}").expect("String write");
    }
    if thumb {
        item.cdn_thumb_url = Some(desc.file_id.clone());
        item.cdn_thumb_key = Some(key);
        item.thumb_size = desc.expected_bytes;
    } else {
        item.cdn_data_url = Some(desc.file_id.clone());
        item.cdn_data_key = Some(key);
        item.data_size = desc.expected_bytes;
        item.full_md5 = desc.expected_md5.clone();
        item.cdn_encry_ver = Some(1);
    }
}

fn non_game(xml: &str) -> bool {
    let Ok(doc) = roxmltree::Document::parse_with_options(
        xml,
        roxmltree::ParsingOptions {
            allow_dtd: false,
            nodes_limit: 256,
            ..Default::default()
        },
    ) else {
        return false;
    };
    // Reject game extensions wherever present, including shared stickers.
    doc.descendants().filter(|n| n.is_element()).all(|n| {
        if n.tag_name().name() == "gameext" {
            return n
                .attribute("type")
                .is_none_or(|s| s.trim().is_empty() || s.trim().parse::<i32>() == Ok(0));
        }
        n.tag_name().name() != "emoji"
            || n.attribute("type")
                .and_then(|s| s.trim().parse::<i32>().ok())
                != Some(2)
            || !n.attribute("md5").is_some_and(game_digest)
    })
}

fn game_digest(value: &str) -> bool {
    [
        "9bd1281af3a31710a45b84d736363691",
        "08f223fa83f1ca34e143d1e580252c7c",
    ]
    .iter()
    .any(|d| value.eq_ignore_ascii_case(d))
}

// The protocol record writer accepts a typed emojiitem fragment. Rebuild only
// the reviewed digest and numeric display metadata; never export the source
// packet, a private CDN URL, TP authorization, text or an encryption key.
pub(super) fn emoji_item(md5: &str, kind: u32, width: u32, height: u32) -> Option<String> {
    if md5.len() != 32
        || !md5.bytes().all(|b| b.is_ascii_hexdigit())
        || game_digest(md5)
        || width > 32768
        || height > 32768
    {
        return None;
    }
    let md5 = md5.to_ascii_lowercase();
    Some(format!(
        concat!(
            "<emojiitem><md5>{}</md5><uiemoticontype>{}</uiemoticontype>",
            "<uigametype>0</uigametype><uigamecontent>0</uigamecontent>",
            "<showrewardtips>0</showrewardtips><uiemoticonwidth>{}</uiemoticonwidth>",
            "<uiemoticonheight>{}</uiemoticonheight></emojiitem>"
        ),
        md5, kind, width, height
    ))
}

fn private_envelope(name: &str) -> bool {
    name.strip_suffix(".xmepriv")
        .is_some_and(|id| crate::text_send::canonical_operation(id.as_bytes()))
}

impl Media {
    fn source(
        &self,
        account: &str,
        source: &str,
        id: &str,
        time: u64,
        reviewed_sender: &str,
    ) -> Result<wire::AddMessage> {
        ensure!(
            !account.is_empty()
                && !source.is_empty()
                && !wechat_ext_compat::peer_identity::ambiguous_group_peer(source)
                && account != source
                && id
                    .parse::<u64>()
                    .is_ok_and(|v| v > 0 && v.to_string() == id)
                && time > 0,
            "invalid source"
        );
        const LIMIT: usize = crate::pictures::MAX_PACKET;
        ensure!(
            !self.packet.is_empty() && self.packet.len() <= LIMIT.div_ceil(3) * 4,
            "invalid media size"
        );
        let packet = STANDARD
            .decode(&self.packet)
            .ok()
            .context("invalid saved media")?;
        ensure!(packet.len() <= LIMIT, "invalid media size");
        let msg = wire::decode_add_message(&packet, account)
            .ok()
            .context("invalid saved message")?;
        if msg.message_type == 49 {
            anyhow::ensure!(
                matches!(
                    (
                        &self.kind,
                        crate::message_projection::permitted_app_type(&msg, account)
                    ),
                    (Kind::File, Some(6)) | (Kind::Sticker, Some(8))
                ),
                "forward not permitted"
            );
        }
        let group_sender = crate::message_projection::group_sender(&msg, account);
        let sender = if msg.outgoing {
            ensure!(msg.from == account && msg.to == source, "invalid recipient");
            account
        } else {
            ensure!(msg.to == account && msg.from == source, "invalid sender");
            if wechat_ext_compat::peer_identity::is_group_peer(source) {
                group_sender.context("no room sender")?
            } else {
                source
            }
        };
        ensure!(
            msg.peer == source
                && msg.server_message_id.as_deref() == Some(id)
                && u64::from(msg.created_at) == time
                && reviewed_sender == sender,
            "saved media changed"
        );
        Ok(msg)
    }
    pub(super) fn project(
        self,
        account: &str,
        source: &str,
        item: &mut RecordDataItem,
    ) -> Result<Option<CopyPlan>> {
        let id = item
            .from_new_msg_id
            .as_deref()
            .context("missing source ID")?;
        let msg = self.source(
            account,
            source,
            id,
            item.src_msg_create_time,
            item.from_user.as_deref().context("missing source sender")?,
        )?;
        let packet = &msg.raw;
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)?
            .as_secs();
        let plan = |p| shareable(p, now);
        let (primary, thumb) = match self.kind {
            Kind::Photo => {
                ensure!(msg.message_type == 3, "not a photo");
                let variant = |v| plan(crate::pictures::plan_for(packet, account, source, id, v));
                item.datatype = 2;
                item.data_fmt = Some("jpg".into());
                (
                    variant(Variant::Standard).or_else(|| variant(Variant::Original)),
                    variant(Variant::Thumbnail),
                )
            }
            Kind::Video => {
                ensure!(msg.message_type == 43, "not a video");
                item.datatype = 4;
                item.data_fmt = Some("mp4".into());
                item.duration = crate::videos::project(&msg, account).0["seconds"]
                    .as_u64()
                    .and_then(|v| v.try_into().ok());
                (
                    plan(crate::videos::plan_for(
                        packet,
                        account,
                        source,
                        id,
                        CopyKind::Standard,
                    )),
                    plan(crate::videos::poster_for(packet, account, source, id)),
                )
            }
            Kind::File => {
                ensure!(msg.message_type == 49, "not a file");
                let (card, _) =
                    crate::attachments::project(&msg, account).context("not a file card")?;
                let name = card["name"].as_str().context("missing file name")?;
                ensure!(
                    self.name.as_deref() == Some(name) && !private_envelope(name),
                    "file not shareable"
                );
                item.datatype = 8;
                item.data_title = Some(name.to_owned());
                item.data_fmt = name
                    .rsplit_once('.')
                    .map(|(_, ext)| ext)
                    .filter(|s| {
                        !s.is_empty()
                            && s.len() <= 64
                            && s.bytes().all(|b| b.is_ascii_alphanumeric())
                    })
                    .map(str::to_owned);
                (
                    plan(crate::attachments::plan_for(packet, account, source, id)),
                    None,
                )
            }
            Kind::Sticker => {
                let md5 = self.sticker_digest(&msg, account)?;
                item.datatype = 37;
                item.data_desc = Some("[Sticker]".into());
                let doc = crate::message_projection::message_xml(&msg, account)
                    .context("invalid sticker")?;
                let root = doc.root_element();
                use wechat_ext_compat::xml_read::{child, leaf};
                let emoji = child(root, "emoji").filter(|e| {
                    msg.message_type == 47
                        && e.attribute("md5")
                            .is_some_and(|v| v.eq_ignore_ascii_case(&md5))
                });
                let number = |key| {
                    emoji
                        .and_then(|e| e.attribute(key))
                        .and_then(|v| v.parse::<u32>().ok())
                        .unwrap_or(0)
                };
                if msg.message_type == 49 {
                    let app = if root.has_tag_name("appmsg") {
                        Some(root)
                    } else {
                        child(root, "appmsg")
                    };
                    item.data_size = app
                        .and_then(|app| child(app, "appattach"))
                        .and_then(|a| child(a, "totallen"))
                        .and_then(leaf)
                        .and_then(|s| s.trim().parse::<u64>().ok())
                        .filter(|v| *v > 0);
                }
                item.preserved_child_xml = Some(
                    emoji_item(&md5, number("type"), number("width"), number("height"))
                        .context("invalid sticker digest")?,
                );
                return Ok(None);
            }
        };
        let Some(primary) = primary else {
            // Only a validated full TP source qualifies. Never replace the
            // reviewed data with a thumbnail, placeholder, or unverified XML.
            let tp = |plan| copyable(plan, now);
            let (data, thumb) = match self.kind {
                Kind::Photo => {
                    let variant = |v| tp(crate::pictures::plan_for(packet, account, source, id, v));
                    (variant(Variant::Standard).or_else(|| variant(Variant::Original)), variant(Variant::Thumbnail))
                }
                Kind::Video => (
                    tp(crate::videos::plan_for(packet, account, source, id, CopyKind::Standard)),
                    tp(crate::videos::poster_for(packet, account, source, id)),
                ),
                Kind::File => (tp(crate::attachments::plan_for(packet, account, source, id)), None),
                Kind::Sticker => anyhow::bail!("invalid copy"),
            };
            return Ok(Some(CopyPlan { data: data.context("no shareable full media object")?, thumb }));
        };
        set_object(item, primary, false);
        if let Some(t) = thumb {
            set_object(item, t, true)
        }
        Ok(None)
    }

    fn sticker_digest(&self, msg: &wire::AddMessage, account: &str) -> Result<String> {
        let content = msg.content_text.as_deref().context("not a sticker")?;
        let content = crate::message_projection::group_sender(msg, account)
            .and_then(|sender| content.strip_prefix(sender)?.strip_prefix(":\n"))
            .unwrap_or(content);
        ensure!(non_game(content), "interactive sticker");
        let (card, _) = match msg.message_type {
            47 => crate::stickers::project(msg, account),
            49 => crate::stickers::project_shared(msg, account).context("not a shared sticker")?,
            _ => anyhow::bail!("not a sticker"),
        };
        let md5 = card["digest"]
            .as_str()
            .filter(|s| s.len() == 32 && s.bytes().all(|b| b.is_ascii_hexdigit()))
            .context("no sticker digest")?;
        ensure!(self.digest.as_deref() == Some(md5), "sticker changed");
        Ok(md5.into())
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Lookup {
    #[serde(default)]
    combined: bool,
    account: String,
    source: String,
    id: String,
    time: u64,
    sender: String,
    media: Media,
}
impl Lookup {
    // Validate before reading even a cached asset. This is a local query, not
    // authorization to send anything; the Swift and transport checks still apply.
    pub(super) fn eligible(self) -> bool {
        if self.combined {
            return self
                .media
                .project(
                    &self.account,
                    &self.source,
                    &mut RecordDataItem {
                        from_new_msg_id: Some(self.id),
                        src_msg_create_time: self.time,
                        from_user: Some(self.sender),
                        ..Default::default()
                    },
                )
                .is_ok();
        }
        let Ok(msg) = self.media.source(
            &self.account,
            &self.source,
            &self.id,
            self.time,
            &self.sender,
        ) else {
            return false;
        };
        let p = &msg.raw;
        let a = &self.account;
        let t = &self.source;
        let id = &self.id;
        match self.media.kind {
            Kind::Photo => {
                msg.message_type == 3
                    && [Variant::Original, Variant::Standard]
                        .iter()
                        .any(|v| crate::pictures::plan_for(p, a, t, id, *v).is_some())
            }
            Kind::Video => {
                msg.message_type == 43
                    && [CopyKind::Original, CopyKind::Standard]
                        .iter()
                        .any(|v| crate::videos::plan_for(p, a, t, id, *v).is_some())
            }
            Kind::File => self.media.name.as_deref().is_some_and(|name| {
                !private_envelope(name)
                    && crate::attachments::project(&msg, a)
                        .is_some_and(|(card, yes)| yes && card["name"].as_str() == Some(name))
            }),
            Kind::Sticker => {
                self.media.sticker_digest(&msg, a).is_ok()
                    && crate::stickers::original_for(p, a, t, id).is_some()
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn separate_forward_excludes_private_envelopes_games_quotes_and_mismatched_sources() {
        let key = "000102030405060708090a0b0c0d0e0f";
        let sum = "0123456789abcdef0123456789abcdef";
        let file = format!("<msg><appmsg><title>note.txt</title><type>6</type><md5>{sum}</md5><appattach><cdnattachurl>file</cdnattachurl><aeskey>{key}</aeskey><totallen>4</totallen></appattach></appmsg></msg>");
        let private = "55555555-5555-4555-8555-555555555555.xmepriv";
        let sticker=format!("<msg><emoji len='32' md5='{sum}' cdnurl='https://wxapp.tc.qq.com/test'/><gameext type='0'/></msg>");
        let eligible = |kind: &str, ty, xml: &str, name: &str, recipient: &str| {
            let packet = crate::fixture_message_kind("peer", recipient, xml, 42, 9, ty);
            let data=serde_json::to_vec(&json!({"account":"own","source":"peer","id":"42","time":9,"sender":"peer","media":{"kind":kind,"packet":STANDARD.encode(packet),"name":name,"digest":sum}})).unwrap();
            unsafe {
                crate::session_ffi::xm_forward_source_eligible(data.as_ptr(), data.len()) != 0
            }
        };
        assert!(eligible("file", 49, &file, "note.txt", "own"));
        assert!(!eligible(
            "file",
            49,
            &file.replace("note.txt", private),
            private,
            "own"
        ));
        assert!(!eligible("file", 49, &file, "another.txt", "own"));
        assert!(!eligible("file", 49, &file, "note.txt", "other"));
        assert!(!eligible(
            "file",
            49,
            &file.replace("<type>6", "<type>57"),
            "note.txt",
            "own"
        ));
        assert!(eligible("sticker", 47, &sticker, "", "own"));
        assert!(!eligible(
            "sticker",
            47,
            &sticker.replace("type='0'", "type='2'"),
            "",
            "own"
        ));
    }
}
