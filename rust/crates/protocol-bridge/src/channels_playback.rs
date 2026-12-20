//! Keep original card evidence account-scoped; only the upstream resolver and
//! its approved transport see post identifiers, playback credentials or URLs.
use wechat_protocol::{wire, ChannelsPost};

pub(crate) const MAX_BYTES: usize = wechat_protocol::media::MAX_CHANNELS_VIDEO_BYTES;
// Range mode allocates only one bounded window. AVAssetResourceLoader's
// length is signed; do not apply the full-file download limit to metadata.
pub(crate) const MAX_STREAM_LENGTH: usize = i64::MAX as usize;
pub(crate) const MAX_PACKET: usize = 24 * 1024;
pub(crate) const MAX_COVER_SOURCE: usize = 2 * 1024 * 1024;
pub(crate) const MAX_COVER: usize = 192 * 1024;

// Shared by the owner's read-only media views, never by a different login.
// The async mutex coalesces refreshes (including requests from other players).
#[derive(Default)]
pub(crate) struct TicketCache(tokio::sync::Mutex<Option<CachedTicket>>);

struct CachedTicket {
    lease: wechat_protocol::AccountLease,
    ticket: std::sync::Arc<wechat_protocol::ChannelsTicket>,
    expires: std::time::Instant,
}

fn ticket_ttl(lifetime: Option<u64>) -> Option<std::time::Duration> {
    let seconds = lifetime.map_or(300, |n| n.saturating_sub(60).min(1800));
    (seconds > 0).then(|| std::time::Duration::from_secs(seconds))
}

impl TicketCache {
    async fn get(
        &self,
        client: &wechat_protocol::NativeClient,
        fence: &impl Fn() -> anyhow::Result<()>,
    ) -> anyhow::Result<std::sync::Arc<wechat_protocol::ChannelsTicket>> {
        use crate::guarded_client::NativeClientGuardedExt;
        let mut slot = self.0.lock().await;
        fence()?;
        let now = std::time::Instant::now();
        if let Some(entry) = slot
            .as_ref()
            .filter(|e| e.expires > now && e.lease.current())
        {
            return Ok(entry.ticket.clone());
        }
        *slot = None;
        let lease = client.account_lease()?;
        let ticket = std::sync::Arc::new(client.channels_ticket_guarded(fence).await?);
        fence()?;
        anyhow::ensure!(lease.current(), "Channels scope ended");
        if let Some(ttl) = ticket_ttl(ticket.lifetime_seconds) {
            *slot = Some(CachedTicket {
                lease,
                ticket: ticket.clone(),
                expires: now + ttl,
            });
        }
        Ok(ticket)
    }

    async fn invalidate(&self, ticket: &std::sync::Arc<wechat_protocol::ChannelsTicket>) {
        let mut slot = self.0.lock().await;
        if slot
            .as_ref()
            .is_some_and(|e| std::sync::Arc::ptr_eq(&e.ticket, ticket))
        {
            *slot = None;
        }
    }
}

/// Resolve exactly one authenticated post. Preview and complete downloads
/// share admission, upstream resolution and the mobile-only compatibility path.
pub(crate) async fn resolve_video(
    cache: &TicketCache,
    client: &wechat_protocol::NativeClient,
    rpc: &wechat_ext_rpc::ExtensionRpcSession,
    post: &ChannelsPost,
    fence: &impl Fn() -> anyhow::Result<()>,
) -> anyhow::Result<wechat_ext_compat::channels_ext::FileVideo> {
    resolve_with_limit(cache, client, rpc, post, MAX_BYTES, fence).await
}

pub(crate) async fn resolve_with_limit(
    cache: &TicketCache,
    client: &wechat_protocol::NativeClient,
    rpc: &wechat_ext_rpc::ExtensionRpcSession,
    post: &ChannelsPost,
    cap: usize,
    fence: &impl Fn() -> anyhow::Result<()>,
) -> anyhow::Result<wechat_ext_compat::channels_ext::FileVideo> {
    use crate::guarded_client::NativeClientGuardedExt;
    let page = client.channels_page_guarded(post, fence).await?;
    let upstream = match cache.get(client, fence).await {
        Ok(ticket) => {
            let result = client
                .channels_media_guarded(post, &ticket, &page, fence)
                .await;
            if result.is_err() {
                cache.invalidate(&ticket).await;
            }
            result
        }
        Err(err) => Err(err),
    };
    drop(page);
    wechat_ext_compat::channels_ext::FileVideo::resolve(upstream, rpc, post, cap, fence).await
}

pub(crate) fn post_for(
    packet: &[u8],
    own: &str,
    thread: &str,
    server_id: &str,
) -> Option<ChannelsPost> {
    crate::message_projection::channels_post(&message_for(packet, own, thread, server_id)?, own)
}

pub(crate) fn covers_for(
    packet: &[u8],
    own: &str,
    thread: &str,
    server_id: &str,
) -> Option<Vec<String>> {
    crate::message_projection::channels_cover_sources(
        &message_for(packet, own, thread, server_id)?,
        own,
    )
}

fn message_for(
    packet: &[u8],
    own: &str,
    thread: &str,
    server_id: &str,
) -> Option<wire::AddMessage> {
    if packet.is_empty()
        || packet.len() > MAX_PACKET
        || !server_id
            .parse::<u64>()
            .is_ok_and(|id| id != 0 && id.to_string() == server_id)
        || wechat_protocol::ordinary_identity(thread).is_err()
    {
        return None;
    }
    let msg = wire::decode_add_message(packet, own).ok()?;
    if (msg.from != own && msg.to != own)
        || msg.peer != thread
        || msg.server_message_id.as_deref() != Some(server_id)
    {
        return None;
    }
    Some(msg)
}

pub(crate) fn verified(bytes: Vec<u8>) -> Option<Vec<u8>> {
    (!bytes.is_empty()
        && bytes.len() <= MAX_BYTES
        && wechat_media::inspect_video_container(&bytes).ok() == Some("video/mp4"))
    .then_some(bytes)
}

/// The upstream Channels resolver still buffers for verification. Keep that
/// buffer in Rust and hand Swift only the receipt for its private file.
pub(crate) async fn stage_verified(
    bytes: &[u8],
    sink: &mut crate::attachment_sink::AttachmentSink,
    current: impl Fn() -> bool,
) -> anyhow::Result<(u64, String)> {
    use sha2::{Digest, Sha256};
    use wechat_protocol::media::AsyncDownloadSink;

    let output = async {
        anyhow::ensure!(
            (1..=MAX_BYTES).contains(&bytes.len()),
            "Invalid verified length"
        );
        let mut digest = Sha256::new();
        for chunk in bytes.chunks(256 * 1024) {
            anyhow::ensure!(current(), "Channels scope ended");
            sink.write_all(chunk).await?;
            digest.update(chunk);
        }
        let length = bytes.len() as u64;
        sink.finish_received(length).await?;
        anyhow::ensure!(current(), "Channels scope ended");
        Ok((length, format!("{:x}", digest.finalize())))
    }
    .await;
    if output.is_err() {
        sink.discard().await;
    }
    output
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use crate::{decode_page, fixture_message_kind, pack_sync, DEMO_ACCOUNT};
    use serde_json::{json, Value};

    pub(crate) const CARD: &str = r#"<msg><appmsg><type>51</type><title>Upgrade notice</title><url>https://invalid.test/upgrade</url><finderFeed><objectId>18446744073709551000</objectId><feedType>4</feedType><nickname>Publisher</nickname><desc>Synthetic Channels post</desc><mediaCount>1</mediaCount><objectNonceId>12345678901234567890_0_private</objectNonceId><mediaList><media><videoPlayDuration>19</videoPlayDuration><url>https://invalid.test/private</url><mediaType>4</mediaType></media></mediaList></finderFeed></appmsg></msg>"#;

    #[test]
    fn channels_ticket_lifetime_reserves_margin_and_caps_server_values() {
        use std::time::Duration;
        assert_eq!(ticket_ttl(None), Some(Duration::from_secs(300)));
        assert_eq!(ticket_ttl(Some(60)), None);
        assert_eq!(ticket_ttl(Some(61)), Some(Duration::from_secs(1)));
        assert_eq!(ticket_ttl(Some(u64::MAX)), Some(Duration::from_secs(1800)));
    }

    #[test]
    fn channels_stage_returns_digest_and_discards_cancelled_write() {
        use crate::attachment_sink::{tests::Temporary, AttachmentSink};
        use sha2::{Digest, Sha256};
        use std::{cell::Cell, io::Read};

        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        let bytes = vec![0x51; 300_000];
        let (tmp, file) = Temporary::new();
        let (cancelled, other) = Temporary::new();
        runtime.block_on(async {
            let mut sink = AttachmentSink::new(file, MAX_BYTES as u64).unwrap();
            let receipt = stage_verified(&bytes, &mut sink, || true).await.unwrap();
            assert_eq!(
                receipt,
                (bytes.len() as u64, format!("{:x}", Sha256::digest(&bytes)))
            );
            let mut written = Vec::new();
            tmp.open().read_to_end(&mut written).unwrap();
            assert_eq!(written, bytes);

            let mut sink = AttachmentSink::new(other, MAX_BYTES as u64).unwrap();
            let checks = Cell::new(0);
            assert!(stage_verified(&bytes, &mut sink, || {
                checks.set(checks.get() + 1);
                checks.get() == 1
            })
            .await
            .is_err());
        });
        assert_eq!(cancelled.size(), 0);
    }

    #[test]
    fn ios_channels_cover_only_resolves_the_current_advertised_post() {
        let fields = "<coverUrl>http://unapproved.example/a</coverUrl><thumbUrl>https://cover.example/opaque.jpg?v=1</thumbUrl>";
        let with_cover = CARD.replace("</media>", &format!("{fields}</media>"));
        let media = fixture_message_kind("peer", DEMO_ACCOUNT, &with_cover, 81, 100, 49);
        assert_eq!(
            covers_for(&media, DEMO_ACCOUNT, "peer", "81").unwrap(),
            ["https://cover.example/opaque.jpg?v=1"]
        );
        for (account, peer, id) in [
            (DEMO_ACCOUNT, "other", "81"),
            ("foreign", "peer", "81"),
            (DEMO_ACCOUNT, "peer", "82"),
        ] {
            assert!(covers_for(&media, account, peer, id).is_none());
        }
        let still = fixture_message_kind(
            "peer",
            DEMO_ACCOUNT,
            &with_cover.replace("<mediaType>4", "<mediaType>2"),
            82,
            101,
            49,
        );
        let packet = pack_sync(&[(5, media), (5, still)], 1, 0).unwrap();
        let page: Value =
            serde_json::from_slice(&decode_page(&packet, &[], DEMO_ACCOUNT).unwrap()).unwrap();
        let video = &page["messages"][0]["attachedLink"];
        let cover = &page["messages"][1]["attachedLink"];
        assert_eq!(video["hasChannelsCover"], true);
        assert!(video["channelsPacket"].is_string());
        assert!(video.get("channelsCoverPacket").is_none());
        assert!(cover["channelsCoverPacket"].is_string());
        assert!(cover["channelsPacket"].is_null());
        assert!(!video.to_string().contains("https://") && !cover.to_string().contains("https://"));
    }

    #[test]
    fn channels_projection_keeps_bare_appmsg_and_cover_only_without_exposing_urls() {
        let bare = CARD
            .strip_prefix("<msg>")
            .unwrap()
            .strip_suffix("</msg>")
            .unwrap();
        let packet = fixture_message_kind("peer", DEMO_ACCOUNT, bare, 91, 100, 49);
        let post = post_for(&packet, DEMO_ACCOUNT, "peer", "91").unwrap();
        assert_eq!(post.object_id, 18446744073709551000);
        let view = crate::message_projection::link_card(
            &wire::decode_add_message(&packet, DEMO_ACCOUNT).unwrap(),
            DEMO_ACCOUNT,
        )
        .unwrap();
        assert_eq!(view["summary"], "Synthetic Channels post");
        assert_eq!(view["source"], "Publisher");
        assert_eq!(view["durationSeconds"], 19);
        assert!(!view.to_string().contains("invalid.test"));
        let raw="<msg><appmsg><type>51</type><finderFeed><mediaList><media><thumbUrl>https://cover.example/card</thumbUrl></media></mediaList></finderFeed></appmsg></msg>";
        let packet = fixture_message_kind("peer", DEMO_ACCOUNT, raw, 92, 100, 49);
        let view = crate::message_projection::link_card(
            &wire::decode_add_message(&packet, DEMO_ACCOUNT).unwrap(),
            DEMO_ACCOUNT,
        )
        .unwrap();
        assert!(view["channelsCoverPacket"].is_string() && view["channelsPacket"].is_null());
        assert!(!view.to_string().contains("cover.example"));
        assert!(post_for(&packet, DEMO_ACCOUNT, "peer", "92").is_none());
        let duplicate = CARD.replace("<type>51</type>", "<type>51</type><type>51</type>");
        let packet = fixture_message_kind("peer", DEMO_ACCOUNT, &duplicate, 93, 100, 49);
        assert!(post_for(&packet, DEMO_ACCOUNT, "peer", "93").is_none());
    }

    #[test]
    fn channels_playback_binds_original_card_and_withholds_non_video() {
        let source = fixture_message_kind("peer", DEMO_ACCOUNT, CARD, 81, 100, 49);
        let post = post_for(&source, DEMO_ACCOUNT, "peer", "81").unwrap();
        assert_eq!(post.object_id, 18_446_744_073_709_551_000);
        assert_eq!(post.nonce_number().unwrap(), 12_345_678_901_234_567_890);
        assert!(!post.page_url().unwrap().contains("invalid.test"));
        for (account, thread, id) in [
            (DEMO_ACCOUNT, "wrong", "81"),
            (DEMO_ACCOUNT, "peer", "82"),
            (DEMO_ACCOUNT, "peer", "081"),
            ("foreign", "peer", "81"),
        ] {
            assert!(post_for(&source, account, thread, id).is_none());
        }
        let multi = CARD.replace("<mediaCount>1", "<mediaCount>2");
        let photo = CARD.replace("<mediaType>4", "<mediaType>2");
        let duplicate = CARD.replace(
            "</mediaList>",
            "<media><mediaType>4</mediaType></media></mediaList>",
        );
        for xml in [multi, photo, duplicate] {
            let packet = fixture_message_kind("peer", DEMO_ACCOUNT, &xml, 81, 100, 49);
            assert!(post_for(&packet, DEMO_ACCOUNT, "peer", "81").is_none());
        }
        let unsupported = fixture_message_kind(
            "peer",
            DEMO_ACCOUNT,
            &CARD.replace("12345678901234567890_0_private", "not_numeric"),
            82,
            101,
            49,
        );
        let packet = pack_sync(&[(5, source), (5, unsupported)], 1, 0).unwrap();
        let page: Value =
            serde_json::from_slice(&decode_page(&packet, &[], DEMO_ACCOUNT).unwrap()).unwrap();
        let visible = &page["messages"][0]["attachedLink"];
        assert_eq!(visible["kind"], "channels");
        assert_eq!(visible["source"], "Publisher");
        assert_eq!(visible["durationSeconds"], 19);
        assert_eq!(visible["url"], Value::Null);
        assert!(visible["channelsPacket"].is_string());
        assert_eq!(
            page["messages"][1]["attachedLink"]["channelsPacket"],
            Value::Null
        );
        assert_eq!(page["deferred"].as_array().unwrap().len(), 1);
        assert_eq!(visible.get("objectId"), None);
        assert_eq!(visible.get("nonce"), None);
        assert!(!serde_json::to_string(&json!(visible))
            .unwrap()
            .contains("https://"));
    }

    #[test]
    fn channels_playback_publishes_only_valid_local_mp4() {
        assert!(verified(vec![]).is_none());
        assert!(verified(b"<html>error</html>".to_vec()).is_none());
        assert!(verified(crate::videos::DEMO_CLIP.to_vec()).is_some());
    }
}
