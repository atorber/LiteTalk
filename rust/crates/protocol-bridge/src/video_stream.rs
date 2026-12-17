//! Foreground-only MP4 preview. URLs, tickets, encryption material and range
//! probes stay in native memory. This is never evidence for saving a file.
use super::{videos, BoundCdn, NativeClientGuardedExt, NativeSession, ProtocolTransport};
use crate::{attachments::DownloadPlan, channels_playback, native_transport::MomentsRangeHttp};
use anyhow::{ensure, Context, Result};
use base64::{engine::general_purpose::STANDARD, Engine};
use serde::Deserialize;
use sha2::{Digest, Sha256};
use std::{
    collections::VecDeque,
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};
use tokio::sync::Mutex as AsyncMutex;
use wechat_protocol::{
    media::{self, CdnRangeProbe, ChannelsRangeHead, ChannelsRangeSink},
    moments::{self, SnsMediaSource, SnsVideoRangeProbe},
    transport::{HttpTransport, TransportFuture},
    AccountLease, ChannelsMedia, ChannelsPost,
};

pub(crate) const WINDOW: usize = 512 * 1024;
const MAX_BUFFERED_FALLBACK_BYTES: u64 = 16 * 1024 * 1024;
const SMALL_PROBE_FALLBACK_BYTES: u64 = 2 * 1024 * 1024;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum ContainerFormat {
    Mp4 = 0,
    Mov = 1,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Input {
    account: String,
    pub generation: u64,
    source: Source,
}

#[derive(Deserialize, serde::Serialize)]
#[serde(tag = "kind", rename_all = "snake_case", deny_unknown_fields)]
enum Source {
    Chat {
        thread: String,
        server_id: String,
        packet: String,
        copy: videos::CopyKind,
    },
    Channels {
        thread: String,
        server_id: String,
        packet: String,
    },
    Favorite {
        selection: super::favorite_assets::Selection,
    },
    Moments {
        post: String,
        version: String,
        index: u32,
    },
}

enum Seed {
    Chat {
        plan: DownloadPlan,
        copy: videos::CopyKind,
    },
    Channels(ChannelsPost),
    Moments(SnsMediaSource),
    Favorite(super::favorite_assets::Selection),
    Storage(wechat_protocol::favorites::FavoriteDownloadDescriptor),
}

type Key = [u8; 32];
type Slot = Arc<AsyncMutex<Option<Cached>>>;
const MAX_PROBES: usize = 16;
const PROBE_TTL: Duration = Duration::from_secs(300);

struct Cached {
    value: Arc<Playback>,
    lease: AccountLease,
    expires: Instant,
}

// One directory per NativeSession. Keys include the exact authenticated source
// and foreground generation. Neither a URL nor credentials leave this process.
#[derive(Default)]
pub(crate) struct Cache(Mutex<VecDeque<(Key, Slot)>>);

impl Cache {
    fn slot(&self, key: Key) -> Result<Slot> {
        let mut entries = self
            .0
            .lock()
            .map_err(|_| anyhow::anyhow!("closed probe cache"))?;
        let slot = if let Some(index) = entries.iter().position(|x| x.0 == key) {
            entries.remove(index).unwrap().1
        } else {
            if entries.len() == MAX_PROBES {
                let idle = entries
                    .iter()
                    .position(|(_, slot)| Arc::strong_count(slot) == 1)
                    .context("all preview slots busy")?;
                entries.remove(idle);
            }
            Arc::new(AsyncMutex::new(None))
        };
        entries.push_back((key, slot.clone()));
        Ok(slot)
    }
}

pub(crate) struct Prepared {
    slot: Slot,
    owner: Box<NativeSession>,
    seed: Seed,
}

impl NativeSession {
    /// Snapshot one authenticated message or exact post version under the owner
    /// lock. All blocking network operations run after dropping that lock.
    pub(crate) fn prepare_video_stream(&self, input: Input) -> Result<(Prepared, AccountLease)> {
        self.ensure_identity()
            .map_err(|_| anyhow::anyhow!("inactive"))?;
        ensure!(
            input.account == self.expected_account && input.generation != 0,
            "wrong scope"
        );
        let key: Key = Sha256::digest(serde_json::to_vec(&(
            &input.account,
            input.generation,
            &input.source,
        ))?)
        .into();
        let seed = match input.source {
            Source::Chat {
                thread,
                server_id,
                packet,
                copy,
            } => {
                ensure!(
                    packet.len() <= videos::MAX_PACKET.div_ceil(3) * 4,
                    "invalid packet"
                );
                let mut plan = videos::plan_for(
                    &STANDARD.decode(packet)?,
                    &input.account,
                    &thread,
                    &server_id,
                    copy,
                )
                .context("invalid video")?;
                if matches!(copy, videos::CopyKind::Standard) {
                    if let DownloadPlan::Cdn(ref mut desc) = plan {
                        desc.strict_size = false;
                    }
                }
                Seed::Chat { plan, copy }
            }
            Source::Channels {
                thread,
                server_id,
                packet,
            } => {
                ensure!(
                    packet.len() <= channels_playback::MAX_PACKET.div_ceil(3) * 4,
                    "invalid card"
                );
                Seed::Channels(
                    channels_playback::post_for(
                        &STANDARD.decode(packet)?,
                        &input.account,
                        &thread,
                        &server_id,
                    )
                    .context("invalid card")?,
                )
            }
            Source::Favorite { selection } => {
                ensure!(!selection.thumbnail, "thumbnail is not video");
                Seed::Favorite(selection)
            }
            Source::Moments {
                post,
                version,
                index,
            } => {
                let object = self
                    .moments
                    .get_post(post.parse()?)
                    .filter(|p| p.id == post && crate::moments::State::version(p) == version)
                    .context("post changed")?;
                let media = object
                    .media
                    .iter()
                    .find(|m| m.index == index)
                    .context("missing slot")?;
                if let Some(channels) = media.channels_post() {
                    Seed::Channels(channels.clone())
                } else {
                    Seed::Moments(media.video_range_source().context("not a video")?)
                }
            }
        };
        let owner = Box::new(self.media_view().map_err(|_| anyhow::anyhow!("inactive"))?);
        let slot = self.video_cache.slot(key)?;
        Ok((Prepared { owner, seed, slot }, self.client.account_lease()?))
    }
}

struct SnsCdn {
    routes: moments::SnsCdnRoutes,
    streams: Arc<dyn wechat_protocol::transport::StreamTransport>,
}

async fn sns_route(
    owner: &NativeSession,
    source: &SnsMediaSource,
    fence: &impl Fn() -> Result<()>,
) -> Result<Option<SnsCdn>> {
    use moments::{SnsDownloadCarrier, SnsDownloadTarget};
    let reply = owner
        .rpc
        .cdn_bootstrap_guarded(
            |state, raw| {
                let routes = moments::decode_sns_cdn_routes(raw, state)?;
                if moments::sns_download_carrier(&routes, source, SnsDownloadTarget::Video)
                    != SnsDownloadCarrier::Cdn
                {
                    return Ok(None);
                }
                // On a phone the mobile pin list must match the authenticated download
                // rule, never the chat or upload servers. No untrusted redirect targets.
                let config = wechat_ext_moments::decode_sns_download_cdn_config(
                    raw,
                    state,
                    wechat_ext_moments::SnsNormalCdnRoute {
                        app_protocol: 3,
                        scene: moments::SNS_VIDEO_APP_TYPE,
                        file_type: moments::SNS_VIDEO_FILE_TYPE,
                        operation: 2,
                    },
                )?;
                Ok(Some((routes, config)))
            },
            fence,
        )
        .await;
    fence()?;
    let (routes, config) = match reply {
        Ok(Some(pair)) => pair,
        Err(error) if wechat_protocol::is_session_rejected(&error) => return Err(error),
        // Missing/unusable download rules keep the scoped HTTPS path.
        _ => return Ok(None),
    };
    let scope = if let Some(allowed) = owner.direct_cdn.clone() {
        let lease = owner.client.account_lease()?;
        Some(
            Arc::new(move || lease.current() && allowed.load(std::sync::atomic::Ordering::Acquire))
                as super::CdnFence,
        )
    } else {
        None
    };
    let streams =
        crate::native_transport::bind_sns_cdn_download_streams(&config, &owner.transport, scope)?;
    Ok(Some(SnsCdn { routes, streams }))
}

enum Carrier {
    Cdn(BoundCdn, media::MediaDescriptor, CdnRangeProbe),
    Favorite(
        BoundCdn,
        wechat_protocol::favorites::FavoriteDownloadDescriptor,
        CdnRangeProbe,
    ),
    Tp(media::TpMediaDescriptor, CdnRangeProbe),
    Buffered(Vec<u8>),
    Channels(ChannelsMedia, Vec<u8>),
    Moments(
        MomentsRangeHttp,
        SnsMediaSource,
        SnsVideoRangeProbe,
        Option<Box<SnsCdn>>,
    ),
}

pub(crate) struct Playback {
    pub length: u64,
    pub format: ContainerFormat,
    transport: ProtocolTransport,
    carrier: Carrier,
}

fn check_prefix(prefix: &[u8], total: u64, cap: usize) -> Result<ContainerFormat> {
    ensure!(
        (16..=cap as u64).contains(&total)
            && prefix.len() >= 16
            && prefix.len() as u64 <= total
            && &prefix[4..8] == b"ftyp",
        "not an MP4 preview"
    );
    let size = u32::from_be_bytes(prefix[..4].try_into()?) as usize;
    ensure!(
        (16..=prefix.len()).contains(&size) && size.is_multiple_of(4),
        "unsupported file type"
    );
    let format = if &prefix[8..12] == b"qt  " {
        ContainerFormat::Mov
    } else {
        ContainerFormat::Mp4
    };
    if prefix.len() as u64 == total {
        let detected = wechat_media::inspect_video_container(prefix)?;
        ensure!(
            matches!(detected, "video/mp4" | "video/quicktime"),
            "unsupported container"
        );
    }
    Ok(format)
}

fn check_chat(
    probe: &CdnRangeProbe,
    expected: Option<u64>,
    md5: Option<&str>,
    allow_server_selected: bool,
) -> Result<ContainerFormat> {
    if allow_server_selected && probe.server_selected {
        ensure!(
            probe.server_md5.is_some()
                && probe
                    .substituted_filetype
                    .is_none_or(|kind| kind == media::MediaQuality::Video.filetype() || kind == 9)
                && (16..=media::MAX_VIDEO_DOWNLOAD_BYTES as u64)
                    .contains(&probe.total_plaintext_bytes),
            "different representation"
        );
    } else {
        ensure!(
            expected == Some(probe.total_plaintext_bytes)
                && !probe.server_selected
                && probe
                    .substituted_filetype
                    .is_none_or(|kind| kind == media::MediaQuality::Video.filetype())
                && md5
                    .zip(probe.server_md5.as_deref())
                    .is_none_or(|(a, b)| a.eq_ignore_ascii_case(b)),
            "different representation"
        );
    }
    check_prefix(
        &probe.head_bytes,
        probe.total_plaintext_bytes,
        media::MAX_VIDEO_DOWNLOAD_BYTES,
    )
}

fn is_stale_probe_error(error: &anyhow::Error) -> bool {
    wechat_protocol::CdnHttpStatus::find(error).is_some()
        || wechat_protocol::ServiceRejected::find(error).is_some_and(|r| r.code == -5_103_017)
}

async fn fallback_download_chat_buffered(
    owner: &NativeSession,
    plan: &DownloadPlan,
    copy: videos::CopyKind,
    fence: &impl Fn() -> Result<()>,
) -> Result<(u64, ContainerFormat, Carrier)> {
    let mut plan = plan.clone();
    let expected_cap = plan.expected_bytes();
    ensure!(
        expected_cap.is_none_or(|n| n <= MAX_BUFFERED_FALLBACK_BYTES),
        "video too large for buffered fallback"
    );
    if matches!(copy, videos::CopyKind::Standard) {
        if let DownloadPlan::Cdn(ref mut desc) = plan {
            desc.strict_size = false;
        }
    }
    let http = owner.transport.http.as_ref();
    let clock = owner.transport.clock.as_ref();
    let mut bytes = Vec::new();
    let receipt = match &plan {
        DownloadPlan::Cdn(desc) => {
            let config = if let Some(route) = videos::cdn_route(desc) {
                owner.client.large_cdn_config_guarded(route, fence).await?
            } else {
                owner.client.cdn_config_guarded(fence).await?
            };
            fence()?;
            let cdn = owner.bind_cdn(config, Duration::from_secs(25))?;
            let progress = |pos: u64, total: Option<u64>| {
                fence()?;
                ensure!(
                    pos <= MAX_BUFFERED_FALLBACK_BYTES
                        && total.is_none_or(|t| t <= MAX_BUFFERED_FALLBACK_BYTES),
                    "video exceeds buffered limit"
                );
                Ok(())
            };
            cdn.download_to_with_progress_async(desc, cdn.http.as_ref(), clock, progress, &mut bytes)
                .await?
        }
        DownloadPlan::Tp(desc) => {
            let progress = |pos: u64, total: Option<u64>| {
                fence()?;
                ensure!(
                    pos <= MAX_BUFFERED_FALLBACK_BYTES
                        && total.is_none_or(|t| t <= MAX_BUFFERED_FALLBACK_BYTES),
                    "video exceeds buffered limit"
                );
                Ok(())
            };
            media::fetch_tp_media_to_async(desc, http, clock, progress, &mut bytes).await?
        }
    };
    fence()?;
    ensure!(videos::verifies(&receipt, &plan), "media_integrity_failed");
    let total = bytes.len() as u64;
    let format = check_prefix(&bytes, total, MAX_BUFFERED_FALLBACK_BYTES as usize)?;
    Ok((total, format, Carrier::Buffered(bytes)))
}

impl Prepared {
    pub(crate) async fn open(mut self, fence: impl Fn() -> Result<()>) -> Result<Opened> {
        if let Seed::Favorite(ref selection) = self.seed {
            use super::favorite_assets::Source;
            use wechat_protocol::favorites::FavoriteDownloadKind as Kind;
            fence()?;
            let lease = self.owner.client.account_lease()?;
            let source = self
                .owner
                .favorite_asset(selection, move || lease.current())
                .await?;
            fence()?;
            self.seed = match source {
                Source::Channels(post) => Seed::Channels(post),
                Source::Storage(desc)
                    if !desc.thumbnail && matches!(desc.kind, Kind::Video | Kind::Sight) =>
                {
                    Seed::Storage(desc)
                }
                _ => anyhow::bail!("not a favorite video"),
            };
        }
        let slot = self.slot.clone();
        let (playback, spare) = {
            let mut locked = slot.lock().await;
            fence()?;
            if let Some(hit) = locked
                .as_ref()
                .filter(|v| v.lease.current() && Instant::now() < v.expires)
            {
                (hit.value.clone(), Some(self))
            } else {
                *locked = None;
                (self.resolve(&mut locked, &fence).await?, None)
            }
        };
        Ok(Opened {
            length: playback.length,
            format: playback.format,
            slot,
            state: AsyncMutex::new((playback, spare)),
        })
    }

    async fn resolve(
        self,
        locked: &mut Option<Cached>,
        fence: &impl Fn() -> Result<()>,
    ) -> Result<Arc<Playback>> {
        let lease = self.owner.client.account_lease()?;
        let value = Arc::new(self.probe(fence).await?);
        fence()?;
        ensure!(lease.current(), "revoked");
        *locked = Some(Cached {
            value: value.clone(),
            lease,
            expires: Instant::now() + PROBE_TTL,
        });
        Ok(value)
    }

    async fn probe(self, fence: impl Fn() -> Result<()>) -> Result<Playback> {
        fence()?;
        let owner = self.owner;
        let transport = owner.transport.clone();
        let http = transport.http.as_ref();
        let clock = transport.clock.as_ref();
        let (length, format, carrier) = match self.seed {
            Seed::Favorite(_) => anyhow::bail!("unresolved favorite"),
            Seed::Storage(desc) => {
                let config = owner.client.cdn_config_guarded(&fence).await?;
                let cdn = owner.bind_cdn(config, Duration::from_secs(25))?;
                fence()?;
                let probe = cdn
                    .probe_favorite_range_async(&desc, cdn.http.as_ref(), clock)
                    .await?;
                let format = check_chat(&probe, desc.expected_bytes, desc.expected_md5.as_deref(), false)?;
                (
                    probe.total_plaintext_bytes,
                    format,
                    Carrier::Favorite(cdn, desc, probe),
                )
            }
            Seed::Chat {
                plan: DownloadPlan::Cdn(ref desc),
                copy,
            } => {
                let allow_server_selected = matches!(copy, videos::CopyKind::Standard);
                let mut retried_stale = false;
                loop {
                    let config = if let Some(route) = videos::cdn_route(desc) {
                        owner.client.large_cdn_config_guarded(route, &fence).await?
                    } else {
                        owner.client.cdn_config_guarded(&fence).await?
                    };
                    fence()?;
                    let cdn = owner.bind_cdn(config, Duration::from_secs(25))?;
                    match cdn
                        .probe_media_range_async(desc, cdn.http.as_ref(), clock)
                        .await
                    {
                        Ok(probe) => {
                            let format = check_chat(
                                &probe,
                                desc.expected_bytes,
                                desc.expected_md5.as_deref(),
                                allow_server_selected,
                            )?;
                            break (
                                probe.total_plaintext_bytes,
                                format,
                                Carrier::Cdn(cdn, desc.clone(), probe),
                            );
                        }
                        Err(error)
                            if (media::RangeUnsupported::find(&error).is_some()
                                || desc
                                    .expected_bytes
                                    .is_some_and(|n| n <= SMALL_PROBE_FALLBACK_BYTES))
                                && desc
                                    .expected_bytes
                                    .is_none_or(|n| n <= MAX_BUFFERED_FALLBACK_BYTES) =>
                        {
                            break fallback_download_chat_buffered(
                                &owner,
                                &DownloadPlan::Cdn(desc.clone()),
                                copy,
                                &fence,
                            )
                            .await?;
                        }
                        Err(error) if !retried_stale && is_stale_probe_error(&error) => {
                            retried_stale = true;
                        }
                        Err(error) => return Err(error),
                    }
                }
            }
            Seed::Chat {
                plan: DownloadPlan::Tp(ref desc),
                copy,
            } => match media::probe_tp_media_range_async(desc, http, clock).await {
                Ok(probe) => {
                    let format = check_chat(&probe, desc.expected_bytes, desc.expected_md5.as_deref(), false)?;
                    (
                        probe.total_plaintext_bytes,
                        format,
                        Carrier::Tp(desc.clone(), probe),
                    )
                }
                Err(error)
                    if (media::RangeUnsupported::find(&error).is_some()
                        || desc
                            .expected_bytes
                            .is_some_and(|n| n <= SMALL_PROBE_FALLBACK_BYTES))
                        && desc
                            .expected_bytes
                            .is_none_or(|n| n <= MAX_BUFFERED_FALLBACK_BYTES) =>
                {
                    fallback_download_chat_buffered(
                        &owner,
                        &DownloadPlan::Tp(desc.clone()),
                        copy,
                        &fence,
                    )
                    .await?
                }
                Err(error) => return Err(error),
            },
            Seed::Channels(post) => {
                let video = channels_playback::resolve_with_limit(
                    &owner.channel_tickets,
                    &owner.client,
                    &owner.rpc,
                    &post,
                    channels_playback::MAX_STREAM_LENGTH,
                    &fence,
                )
                .await?;
                let wechat_ext_compat::channels_ext::FileVideo::Standard(material) = video else {
                    anyhow::bail!("complete download required");
                };
                fence()?;
                let (total, prefix) = channel_window(&material, http, 0, 131_071, None).await?;
                let format = check_prefix(&prefix, total, channels_playback::MAX_STREAM_LENGTH)?;
                (total, format, Carrier::Channels(material, prefix))
            }
            Seed::Moments(source) => {
                let tls = MomentsRangeHttp::new(&source, owner.moments_http_profile.clone())?;
                let mut refreshed = false;
                let (probe, cdn) = loop {
                    let Some(route) = sns_route(&owner, &source, &fence).await? else {
                        break (
                            moments::probe_sns_video_range_https(&source, &tls).await?,
                            None,
                        );
                    };
                    fence()?;
                    match moments::probe_sns_video_range_cdn(
                        &route.routes,
                        &source,
                        route.streams.as_ref(),
                        &tls,
                        clock,
                    )
                    .await
                    {
                        Ok(probe) => break (probe, Some(Box::new(route))),
                        Err(error) if !refreshed && error.is::<moments::SnsRouteStale>() => {
                            refreshed = true
                        }
                        Err(error) => return Err(error),
                    }
                };
                let format = check_prefix(
                    &probe.prefix_plain,
                    probe.total_bytes,
                    moments::MAX_SNS_VIDEO_BYTES,
                )?;
                (
                    probe.total_bytes,
                    format,
                    Carrier::Moments(tls, source, probe, cdn),
                )
            }
        };
        fence()?;
        Ok(Playback {
            length,
            format,
            transport,
            carrier,
        })
    }
}

fn end_of(start: u64, len: usize, total: u64) -> Option<u64> {
    if !(1..=WINDOW).contains(&len) {
        return None;
    }
    start
        .checked_add(len as u64)?
        .checked_sub(1)
        .filter(|end| *end < total)
}

/// One independently cancellable reader. A stale cached source can be probed
/// once more, only before delivering this window and only for the same variant.
pub(crate) struct Opened {
    pub length: u64,
    pub format: ContainerFormat,
    slot: Slot,
    state: AsyncMutex<(Arc<Playback>, Option<Prepared>)>,
}

impl Opened {
    pub(crate) async fn read(
        &self,
        start: u64,
        len: usize,
        fence: impl Fn() -> Result<()>,
    ) -> Result<Vec<u8>> {
        let mut state = self.state.lock().await;
        fence()?;
        let error = match state.0.read(start, len).await {
            Ok(bytes) => return Ok(bytes),
            Err(error) => error,
        };
        fence()?;
        let mut slot = self.slot.lock().await;
        if slot
            .as_ref()
            .is_some_and(|entry| Arc::ptr_eq(&entry.value, &state.0))
        {
            *slot = None;
        }
        if media::RangeUnsupported::find(&error).is_some() {
            if let Some(prepared) = state.1.take() {
                if let Seed::Chat { ref plan, copy } = prepared.seed {
                    if plan
                        .expected_bytes()
                        .is_none_or(|n| n <= MAX_BUFFERED_FALLBACK_BYTES)
                    {
                        let (total, format, carrier) =
                            fallback_download_chat_buffered(&prepared.owner, plan, copy, &fence)
                                .await?;
                        ensure!(
                            self.length == total && self.format == format,
                            "changed video"
                        );
                        let new = Arc::new(Playback {
                            length: total,
                            format,
                            transport: prepared.owner.transport.clone(),
                            carrier,
                        });
                        state.0 = new;
                        drop(slot);
                        fence()?;
                        return state.0.read(start, len).await;
                    }
                }
            }
            return Err(error);
        }
        if wechat_protocol::CdnHttpStatus::find(&error).is_none()
            && !error.is::<moments::SnsRouteStale>()
        {
            return Err(error);
        }
        let Some(prepared) = state.1.take() else {
            return Err(error);
        };
        let new = if let Some(hit) = slot
            .as_ref()
            .filter(|e| e.lease.current() && e.expires > Instant::now())
        {
            hit.value.clone()
        } else {
            prepared.resolve(&mut slot, &fence).await?
        };
        drop(slot);
        ensure!(
            self.length == new.length && state.0.identity() == new.identity(),
            "changed video"
        );
        state.0 = new;
        fence()?;
        state.0.read(start, len).await
    }
}

impl Playback {
    fn identity(&self) -> (&str, &[u8]) {
        match &self.carrier {
            Carrier::Favorite(_, _, p) | Carrier::Cdn(_, _, p) | Carrier::Tp(_, p) => {
                (&p.variant_tag, &p.head_bytes)
            }
            Carrier::Buffered(buf) => ("buffered", &buf[..buf.len().min(64)]),
            Carrier::Channels(_, prefix) => ("channels", prefix),
            Carrier::Moments(_, _, probe, _) => ("moments", &probe.prefix_plain),
        }
    }
    pub(crate) async fn read(&self, start: u64, len: usize) -> Result<Vec<u8>> {
        let end = end_of(start, len, self.length).context("invalid range")?;
        let clock = self.transport.clock.as_ref();
        let http = self.transport.http.as_ref();
        let mut bytes = Vec::with_capacity(len);
        match &self.carrier {
            Carrier::Buffered(buf) => {
                bytes.extend_from_slice(&buf[start as usize..=end as usize]);
            }
            Carrier::Favorite(cdn, desc, probe) => {
                let prefix_len = probe.head_bytes.len() as u64;
                let next = start.max(prefix_len);
                if start < next {
                    bytes.extend_from_slice(
                        &probe.head_bytes[start as usize..next.min(end + 1) as usize],
                    );
                }
                if next <= end {
                    cdn.stream_favorite_range_async(
                        desc,
                        probe,
                        next,
                        end,
                        cdn.http.as_ref(),
                        clock,
                        &mut bytes,
                    )
                    .await?;
                }
            }
            Carrier::Cdn(cdn, desc, probe) => {
                let prefix_len = probe.head_bytes.len() as u64;
                let next = start.max(prefix_len);
                if start < next {
                    bytes.extend_from_slice(
                        &probe.head_bytes[start as usize..next.min(end + 1) as usize],
                    );
                }
                if next <= end {
                    cdn.stream_media_range_async(
                        desc,
                        probe,
                        next,
                        end,
                        cdn.http.as_ref(),
                        clock,
                        &mut bytes,
                    )
                    .await?;
                }
            }
            Carrier::Tp(desc, probe) => {
                let prefix_len = probe.head_bytes.len() as u64;
                let next = start.max(prefix_len);
                if start < next {
                    bytes.extend_from_slice(
                        &probe.head_bytes[start as usize..next.min(end + 1) as usize],
                    );
                }
                if next <= end {
                    media::stream_tp_media_range_async(
                        desc, probe, next, end, http, clock, &mut bytes,
                    )
                    .await?;
                }
            }
            Carrier::Channels(material, prefix) => {
                let next = start.max(prefix.len() as u64);
                if start < next {
                    bytes.extend_from_slice(&prefix[start as usize..next.min(end + 1) as usize]);
                }
                if next <= end {
                    let (_, rest) =
                        channel_window(material, http, next, end, Some(self.length)).await?;
                    bytes.extend(rest);
                }
            }
            Carrier::Moments(tls, source, probe, Some(cdn)) => {
                moments::stream_sns_video_range_cdn(
                    &cdn.routes,
                    source,
                    probe,
                    start,
                    end,
                    cdn.streams.as_ref(),
                    tls,
                    clock,
                    &mut bytes,
                )
                .await?;
            }
            Carrier::Moments(tls, source, probe, None) => {
                moments::stream_sns_video_range_https(source, probe, start, end, tls, &mut bytes)
                    .await?;
            }
        }
        ensure!(bytes.len() == len, "short range");
        Ok(bytes)
    }
}

struct ChannelWindow {
    start: u64,
    end: u64,
    expected: Option<u64>,
    total: Option<u64>,
    bytes: Vec<u8>,
}

impl ChannelsRangeSink for ChannelWindow {
    fn head<'a>(&'a mut self, head: ChannelsRangeHead) -> TransportFuture<'a, Result<()>> {
        Box::pin(async move {
            let total = head.total_bytes.context("unknown length")?;
            ensure!(
                self.total.is_none()
                    && head.status == 206
                    && head.start == self.start
                    && total > self.start
                    && total <= channels_playback::MAX_STREAM_LENGTH as u64
                    && self.expected.is_none_or(|expected| expected == total),
                "changed video"
            );
            self.end = self.end.min(total - 1);
            ensure!(
                head.end == Some(self.end)
                    && head
                        .content_length
                        .is_none_or(|n| n == self.end - self.start + 1),
                "invalid window"
            );
            self.total = Some(total);
            Ok(())
        })
    }

    fn chunk<'a>(&'a mut self, bytes: Vec<u8>) -> TransportFuture<'a, Result<()>> {
        Box::pin(async move {
            ensure!(
                self.total.is_some()
                    && self.bytes.len().saturating_add(bytes.len()) as u64
                        <= self.end - self.start + 1,
                "unexpected bytes"
            );
            self.bytes.extend(bytes);
            Ok(())
        })
    }
}

async fn channel_window(
    material: &ChannelsMedia,
    http: &dyn HttpTransport,
    start: u64,
    end: u64,
    total: Option<u64>,
) -> Result<(u64, Vec<u8>)> {
    let mut window = ChannelWindow {
        start,
        end,
        expected: total.or(material.file_size).or(material.cdn_file_size),
        total: None,
        bytes: Vec::new(),
    };
    media::stream_channels_video_range_async(material, Some((start, Some(end))), http, &mut window)
        .await?;
    ensure!(
        window.bytes.len() as u64 == window.end - start + 1,
        "short window"
    );
    Ok((window.total.context("missing headers")?, window.bytes))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn video_stream_probe_slots_coalesce_and_bound_idle_entries() {
        let cache = Cache::default();
        let a = cache.slot([1; 32]).unwrap();
        assert!(Arc::ptr_eq(&a, &cache.slot([1; 32]).unwrap()));
        let separate = Cache::default();
        assert!(!Arc::ptr_eq(&a, &separate.slot([1; 32]).unwrap()));
        let guard = a.try_lock().unwrap();
        assert!(cache.slot([1; 32]).unwrap().try_lock().is_err());
        for i in 2..50 {
            drop(cache.slot([i; 32]).unwrap());
        }
        assert_eq!(cache.0.lock().unwrap().len(), MAX_PROBES);
        drop(guard);
        assert!(Arc::ptr_eq(&a, &cache.slot([1; 32]).unwrap()));
    }

    #[test]
    fn video_stream_controls_are_closed_over_authenticated_sources() {
        let decode = |source: &str| {
            serde_json::from_str::<Input>(&format!(
                r#"{{"account":"fixture","generation":1,"source":{source}}}"#
            ))
            .is_ok()
        };
        assert!(decode(
            r#"{"kind":"chat","thread":"a","server_id":"3","packet":"AQ==","copy":"standard"}"#
        ));
        assert!(decode(
            r#"{"kind":"channels","thread":"a","server_id":"3","packet":"AQ=="}"#
        ));
        assert!(decode(
            r#"{"kind":"moments","post":"3","version":"v","index":1}"#
        ));
        assert!(!decode(
            r#"{"kind":"moments","post":"3","version":"v","index":1,"url":"https://example.org"}"#
        ));
        assert!(!decode(
            r#"{"kind":"moments","post":"3","version":"v","index":4294967296}"#
        ));
        assert!(!decode(
            r#"{"kind":"chat","thread":"a","server_id":"3","packet":"AA==","copy":"thumbnail"}"#
        ));
    }

    #[test]
    fn video_stream_window_and_type_limits() {
        assert_eq!(end_of(4, 5, 9), Some(8));
        assert_eq!(end_of(4, 6, 9), None);
        assert_eq!(end_of(0, 0, 9), None);
        assert_eq!(end_of(u64::MAX, 1, u64::MAX), None);
        assert_eq!(end_of(0, WINDOW + 1, u64::MAX), None);
        let head = b"\0\0\0\x10ftypisom\0\0\0\0";
        assert_eq!(check_prefix(head, 40, 40).unwrap(), ContainerFormat::Mp4);
        assert!(check_prefix(head, 41, 40).is_err());
        assert!(check_prefix(head, 16, 40).is_err());
        assert!(check_prefix(b"<html>not a movie</html>", 60, 80).is_err());
        assert_eq!(
            check_prefix(b"\0\0\0\x10ftypqt  \0\0\0\0", 40, 80).unwrap(),
            ContainerFormat::Mov
        );
    }

    /// Exercise the actual upstream encrypted reader at the prefix, random
    /// unaligned offsets, near EOF and on a mismatching server response.
    #[test]
    fn video_stream_tp_reads_exact_windows_without_a_network() {
        use aes::cipher::{BlockEncrypt, KeyInit};
        use std::sync::{
            atomic::{AtomicBool, Ordering},
            Arc,
        };
        use wechat_protocol::transport::{HttpRequest, HttpResponse, SystemClock};
        struct Fixture {
            encrypted: Vec<u8>,
            shifted: AtomicBool,
        }
        impl HttpTransport for Fixture {
            fn send<'a>(&'a self, req: HttpRequest) -> TransportFuture<'a, Result<HttpResponse>> {
                Box::pin(async move {
                    let range = req.headers.iter().find(|(k, _)| k == "Range").unwrap();
                    let (start, end) = range
                        .1
                        .strip_prefix("bytes=")
                        .unwrap()
                        .split_once('-')
                        .unwrap();
                    let start = start.parse::<usize>()?;
                    let end = end.parse::<usize>()?.min(self.encrypted.len() - 1);
                    let reported = start + usize::from(self.shifted.load(Ordering::Relaxed));
                    assert!(end - start < WINDOW);
                    Ok(HttpResponse {
                        status: 206,
                        headers: vec![(
                            "Content-Range".into(),
                            format!("bytes {reported}-{end}/{}", self.encrypted.len()),
                        )],
                        body: self.encrypted[start..=end].to_vec(),
                    })
                })
            }
        }
        let mut data = videos::DEMO_CLIP.to_vec();
        let pad_box = WINDOW + 4096;
        data.extend((pad_box as u32).to_be_bytes());
        data.extend(b"free");
        data.extend((0..pad_box - 8).map(|i| i as u8));
        assert_eq!(
            wechat_media::inspect_video_container(&data).unwrap(),
            "video/mp4"
        );
        let key = vec![0x12; 16];
        let cipher = aes::Aes128::new_from_slice(&key).unwrap();
        let mut encrypted = data.clone();
        let padding = 16 - data.len() % 16;
        encrypted.resize(data.len() + padding, padding as u8);
        for block in encrypted.as_chunks_mut::<16>().0 {
            cipher.encrypt_block(aes::Block::from_mut_slice(block));
        }
        let fixture = Arc::new(Fixture {
            encrypted,
            shifted: AtomicBool::new(false),
        });
        let tcp = crate::native_transport::ApprovedTcp::new([(
            "unused.invalid".into(),
            "127.0.0.1:1".parse().unwrap(),
        )])
        .unwrap();
        let transport =
            ProtocolTransport::new(Arc::new(tcp), fixture.clone(), Arc::new(SystemClock::new()));
        let desc = media::TpMediaDescriptor {
            url: "https://wwfile.work.weixin.qq.com/fixture".into(),
            auth_key: "fixture".into(),
            aes_key: key,
            quality: media::MediaQuality::Video,
            expected_bytes: Some(data.len() as u64),
            expected_md5: None,
            strict_size: true,
            expires_at: None,
        };
        tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap()
            .block_on(async {
                let probe = media::probe_tp_media_range_async(
                    &desc,
                    transport.http.as_ref(),
                    transport.clock.as_ref(),
                )
                .await
                .unwrap();
                check_chat(&probe, desc.expected_bytes, None, false).unwrap();
                assert!(check_chat(&probe, Some(1), None, false).is_err());
                let playback = Playback {
                    length: probe.total_plaintext_bytes,
                    format: ContainerFormat::Mp4,
                    transport,
                    carrier: Carrier::Tp(desc, probe),
                };
                for (start, count) in [
                    (0, 2),
                    (data.len() - 53, 53),
                    (65_519, 48),
                    (202_777, 2037),
                    (0, WINDOW),
                ] {
                    assert_eq!(
                        playback.read(start as u64, count).await.unwrap(),
                        &data[start..start + count]
                    );
                }
                fixture.shifted.store(true, Ordering::Relaxed);
                assert!(playback.read(209_123, 23).await.is_err());
                assert!(playback.read(data.len() as u64, 1).await.is_err());
            });
    }

    #[test]
    fn video_stream_channels_rejects_shifted_or_changed_ranges_and_overrun() {
        let rt = tokio::runtime::Builder::new_current_thread()
            .build()
            .unwrap();
        rt.block_on(async {
            let mut sink = ChannelWindow {
                start: 4,
                end: 7,
                expected: Some(20),
                total: None,
                bytes: vec![],
            };
            let head = ChannelsRangeHead {
                status: 206,
                start: 4,
                end: Some(7),
                total_bytes: Some(20),
                content_length: Some(4),
                content_type: "video/mp4".into(),
            };
            let large = channels_playback::MAX_BYTES as u64 + 1024;
            let mut bounded = ChannelWindow {
                start: 4,
                end: 7,
                expected: None,
                total: None,
                bytes: vec![],
            };
            bounded
                .head(ChannelsRangeHead {
                    total_bytes: Some(large),
                    ..head.clone()
                })
                .await
                .unwrap();
            assert_eq!(bounded.total, Some(large));
            assert!(bounded.bytes.capacity() <= WINDOW);
            assert!(bounded.chunk(vec![0; 5]).await.is_err());
            assert!(sink.chunk(vec![1]).await.is_err());
            assert!(sink
                .head(ChannelsRangeHead {
                    start: 5,
                    ..head.clone()
                })
                .await
                .is_err());
            assert!(sink
                .head(ChannelsRangeHead {
                    status: 200,
                    ..head.clone()
                })
                .await
                .is_err());
            assert!(sink
                .head(ChannelsRangeHead {
                    total_bytes: Some(21),
                    ..head.clone()
                })
                .await
                .is_err());
            sink.head(head.clone()).await.unwrap();
            assert!(sink.head(head).await.is_err());
            sink.chunk(vec![1, 2, 3, 4]).await.unwrap();
            assert!(sink.chunk(vec![5]).await.is_err());
            assert_eq!(sink.bytes, [1, 2, 3, 4]);
        });
    }

    #[test]
    fn video_stream_accepts_server_selected_standard_copy_and_rejects_original() {
        use aes::cipher::{BlockEncrypt, KeyInit};
        use std::sync::Arc;
        use wechat_protocol::media::{
            pack_cdn, unpack_cdn, CdnClient, CdnConfig, CdnFields, MediaDescriptor, MediaQuality,
        };
        use wechat_protocol::transport::{HttpRequest, HttpResponse, SystemClock};

        let mut data = videos::DEMO_CLIP.to_vec();
        data.resize(65_536 + 123, 0);
        let key = vec![0x24; 16];
        let cipher = aes::Aes128::new_from_slice(&key).unwrap();
        let mut encrypted = data.clone();
        let padding = 16 - data.len() % 16;
        encrypted.resize(data.len() + padding, padding as u8);
        for block in encrypted.as_chunks_mut::<16>().0 {
            cipher.encrypt_block(aes::Block::from_mut_slice(block));
        }
        let server_md5 = hex::encode(wechat_protocol::crypto::md5(&data));

        struct TranscodedCdn {
            encrypted: Vec<u8>,
            raw_size: usize,
            raw_md5: String,
        }
        impl HttpTransport for TranscodedCdn {
            fn send<'a>(&'a self, req: HttpRequest) -> TransportFuture<'a, Result<HttpResponse>> {
                Box::pin(async move {
                    let fields = unpack_cdn(&req.body)?;
                    let start = fields
                        .get("rangestart")
                        .and_then(|v| std::str::from_utf8(v).ok())
                        .and_then(|s| s.parse::<usize>().ok())
                        .unwrap_or(0);
                    let end = fields
                        .get("rangeend")
                        .and_then(|v| std::str::from_utf8(v).ok())
                        .and_then(|s| s.parse::<usize>().ok())
                        .unwrap_or(self.encrypted.len() - 1)
                        .min(self.encrypted.len() - 1);
                    let reply = CdnFields::from([
                        ("retcode".into(), b"0".to_vec()),
                        ("rangestart".into(), start.to_string().into_bytes()),
                        ("rangeend".into(), end.to_string().into_bytes()),
                        ("totalsize".into(), self.encrypted.len().to_string().into_bytes()),
                        ("istrans".into(), b"13".to_vec()),
                        ("videoformat".into(), b"1".to_vec()),
                        ("ver".into(), b"0".to_vec()),
                        ("substituteftype".into(), b"9".to_vec()),
                        ("rawfilesize".into(), self.raw_size.to_string().into_bytes()),
                        ("rawfilemd5".into(), self.raw_md5.as_bytes().to_vec()),
                        ("filedata".into(), self.encrypted[start..=end].to_vec()),
                    ]);
                    Ok(HttpResponse {
                        status: 200,
                        headers: vec![],
                        body: pack_cdn(&reply)?,
                    })
                })
            }
        }
        let cdn_http = Arc::new(TranscodedCdn {
            encrypted,
            raw_size: data.len(),
            raw_md5: server_md5,
        });
        let client = CdnClient::new(
            CdnConfig {
                version: 1,
                uin: 12345,
                client_version: 456,
                client_os_type: "fixture".into(),
                auth_key: b"fixture-auth".to_vec(),
                server_ips: vec!["1.1.1.1".parse().unwrap()],
                front_id: 0,
                location: None,
            },
            Duration::from_secs(5),
        )
        .unwrap();
        let desc = MediaDescriptor {
            file_id: "fixture-id".into(),
            aes_key: key,
            quality: MediaQuality::Video,
            expected_bytes: Some(200_000),
            expected_md5: Some("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa".into()),
            strict_size: false,
            expires_at: None,
        };
        let rt = tokio::runtime::Builder::new_current_thread()
            .build()
            .unwrap();
        rt.block_on(async {
            let probe = client
                .probe_media_range_async(&desc, cdn_http.as_ref(), &SystemClock::new())
                .await
                .unwrap();
            assert!(probe.server_selected);
            assert_eq!(
                check_chat(
                    &probe,
                    desc.expected_bytes,
                    desc.expected_md5.as_deref(),
                    true
                )
                .unwrap(),
                ContainerFormat::Mp4
            );
            assert!(check_chat(
                &probe,
                desc.expected_bytes,
                desc.expected_md5.as_deref(),
                false
            )
            .is_err());
        });
    }

    #[test]
    fn video_stream_serves_head_bytes_and_buffered_fallback_without_network() {
        use aes::cipher::{BlockEncrypt, KeyInit};
        use std::sync::{
            atomic::{AtomicUsize, Ordering},
            Arc,
        };
        use wechat_protocol::transport::{HttpRequest, HttpResponse, SystemClock};
        struct CountingTp {
            encrypted: Vec<u8>,
            calls: AtomicUsize,
        }
        impl HttpTransport for CountingTp {
            fn send<'a>(&'a self, _req: HttpRequest) -> TransportFuture<'a, Result<HttpResponse>> {
                Box::pin(async move {
                    self.calls.fetch_add(1, Ordering::Relaxed);
                    Ok(HttpResponse {
                        status: 206,
                        headers: vec![(
                            "Content-Range".into(),
                            format!("bytes 0-{}/{}", self.encrypted.len() - 1, self.encrypted.len()),
                        )],
                        body: self.encrypted.clone(),
                    })
                })
            }
        }
        let data = videos::DEMO_CLIP.to_vec();
        let key = vec![0x11; 16];
        let cipher = aes::Aes128::new_from_slice(&key).unwrap();
        let mut encrypted = data.clone();
        let padding = 16 - data.len() % 16;
        encrypted.resize(data.len() + padding, padding as u8);
        for block in encrypted.as_chunks_mut::<16>().0 {
            cipher.encrypt_block(aes::Block::from_mut_slice(block));
        }
        let fixture = Arc::new(CountingTp {
            encrypted,
            calls: AtomicUsize::new(0),
        });
        let tcp = crate::native_transport::ApprovedTcp::new([(
            "unused.invalid".into(),
            "127.0.0.1:1".parse().unwrap(),
        )])
        .unwrap();
        let transport = ProtocolTransport::new(
            Arc::new(tcp),
            fixture.clone(),
            Arc::new(SystemClock::new()),
        );
        let desc = media::TpMediaDescriptor {
            url: "https://wwfile.work.weixin.qq.com/fixture".into(),
            auth_key: "fixture".into(),
            aes_key: key,
            quality: media::MediaQuality::Video,
            expected_bytes: Some(data.len() as u64),
            expected_md5: None,
            strict_size: true,
            expires_at: None,
        };
        let rt = tokio::runtime::Builder::new_current_thread()
            .build()
            .unwrap();
        rt.block_on(async {
            let probe = media::probe_tp_media_range_async(
                &desc,
                transport.http.as_ref(),
                transport.clock.as_ref(),
            )
            .await
            .unwrap();
            let calls_after_probe = fixture.calls.load(Ordering::Relaxed);
            let tp_playback = Playback {
                length: data.len() as u64,
                format: ContainerFormat::Mp4,
                transport: transport.clone(),
                carrier: Carrier::Tp(desc, probe),
            };
            assert_eq!(tp_playback.read(0, data.len()).await.unwrap(), data);
            assert_eq!(fixture.calls.load(Ordering::Relaxed), calls_after_probe);

            let buffered_playback = Playback {
                length: data.len() as u64,
                format: ContainerFormat::Mp4,
                transport,
                carrier: Carrier::Buffered(data.clone()),
            };
            assert_eq!(buffered_playback.read(8, 32).await.unwrap(), data[8..40]);
        });
    }
}
