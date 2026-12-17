use crate::native_session::SessionError;
use serde::Deserialize;
use std::io::Cursor;
use std::sync::{
    atomic::{AtomicBool, Ordering},
    Arc,
};

/// Fixed classifications and an optional domain/status only. No URL, response
/// body, query, cookie, account or socket address is carried across FFI.
#[derive(Debug, serde::Serialize)]
pub(crate) struct Failure {
    pub code: &'static str,
    pub stage: &'static str,
    pub host: Option<String>,
    pub http_status: Option<u16>,
    pub cdn_errno: Option<i32>,
}
impl Failure {
    pub fn new(code: &'static str, stage: &'static str) -> Self {
        Self {
            code,
            stage,
            host: None,
            http_status: None,
            cdn_errno: None,
        }
    }
}
impl From<SessionError> for Failure {
    fn from(error: SessionError) -> Self {
        match error {
            SessionError::Terminal => Self::new("cancelled", "cancelled"),
            SessionError::MediaStorage => Self::new("media_storage", "storage"),
            SessionError::MediaFormat => Self::new("media_format", "format"),
            SessionError::MediaLimit => Self::new("media_limit", "limit"),
            _ => Self::new("media_unavailable", "local"),
        }
    }
}

/// CDN headers derived from the accepted session's platform profile, not UI input.
#[derive(Clone)]
pub(crate) struct HttpProfile {
    pub version: u32,
    pub os: String,
}
impl HttpProfile {
    pub fn headers(&self, sequence: u32) -> Option<Vec<(String, String)>> {
        if sequence == 0
            || self.os.is_empty()
            || self.os.len() > 128
            || !self.os.bytes().all(|b| b.is_ascii_graphic() || b == b' ')
        {
            return None;
        }
        Some(vec![
            ("Accept-Encoding".into(), "identity".into()),
            ("User-Agent".into(), "MicroMessenger Client".into()),
            ("C-Seq".into(), sequence.to_string()),
            ("X-TaskId".into(), sequence.to_string()),
            ("X-Client-Os".into(), self.os.clone()),
            ("X-Client-Version".into(), format!("{:X}", self.version)),
        ])
    }
}

/// Frozen account-owned source. Network I/O never holds the session-state lock.
pub(crate) struct Job {
    profile: HttpProfile,
    source: Option<wechat_ext_moments::MomentMediaSource>,
    channels: Option<(
        Arc<crate::channels_playback::TicketCache>,
        wechat_protocol::ChannelsPost,
        wechat_protocol::NativeClient,
        Arc<wechat_ext_rpc::ExtensionRpcSession>,
        wechat_protocol::transport::ProtocolTransport,
    )>,
    comment_emoji: Option<(
        wechat_ext_moments::MomentCommentEmoji,
        wechat_protocol::NativeClient,
        Arc<dyn wechat_protocol::transport::HttpTransport>,
    )>,
    preview: bool,
    lease: wechat_protocol::AccountLease,
    sns_cdn: Option<(
        wechat_protocol::moments::SnsMediaSource,
        wechat_protocol::moments::SnsDownloadTarget,
        Arc<wechat_ext_rpc::ExtensionRpcSession>,
        wechat_protocol::transport::ProtocolTransport,
        Option<Arc<AtomicBool>>,
    )>,
}
impl Job {
    pub fn new(
        source: wechat_ext_moments::MomentMediaSource,
        preview: bool,
        lease: wechat_protocol::AccountLease,
        profile: HttpProfile,
    ) -> Self {
        Self {
            profile,
            source: Some(source),
            channels: None,
            comment_emoji: None,
            preview,
            lease,
            sns_cdn: None,
        }
    }
    pub fn with_sns_cdn(
        mut self,
        source: wechat_protocol::moments::SnsMediaSource,
        target: wechat_protocol::moments::SnsDownloadTarget,
        rpc: Arc<wechat_ext_rpc::ExtensionRpcSession>,
        transport: wechat_protocol::transport::ProtocolTransport,
        direct_cdn: Option<Arc<AtomicBool>>,
    ) -> Self {
        self.sns_cdn = Some((source, target, rpc, transport, direct_cdn));
        self
    }
    pub fn channels(
        tickets: Arc<crate::channels_playback::TicketCache>,
        post: wechat_protocol::ChannelsPost,
        client: wechat_protocol::NativeClient,
        rpc: Arc<wechat_ext_rpc::ExtensionRpcSession>,
        transport: wechat_protocol::transport::ProtocolTransport,
        lease: wechat_protocol::AccountLease,
        profile: HttpProfile,
    ) -> Self {
        Self {
            source: None,
            channels: Some((tickets, post, client, rpc, transport)),
            comment_emoji: None,
            preview: false,
            lease,
            profile,
            sns_cdn: None,
        }
    }
    pub fn comment_emoji(
        emoji: wechat_ext_moments::MomentCommentEmoji,
        client: wechat_protocol::NativeClient,
        http: Arc<dyn wechat_protocol::transport::HttpTransport>,
        lease: wechat_protocol::AccountLease,
        profile: HttpProfile,
    ) -> Self {
        Self {
            profile,
            source: None,
            channels: None,
            comment_emoji: Some((emoji, client, http)),
            preview: false,
            lease,
            sns_cdn: None,
        }
    }
    pub fn current(&self) -> bool {
        self.lease.current()
    }
    pub async fn run(
        &self,
        allowed: Arc<AtomicBool>,
        scope: Arc<AtomicBool>,
        transfer: Arc<AtomicBool>,
    ) -> Result<(Vec<u8>, &'static str), Failure> {
        let lease = self.lease.clone();
        let current = move || {
            lease.current()
                && allowed.load(Ordering::Acquire)
                && scope.load(Ordering::Acquire)
                && transfer.load(Ordering::Acquire)
        };
        if !current() {
            return Err(SessionError::Terminal.into());
        }
        let cap = if self.preview {
            MAX_IMAGE_SOURCE
        } else {
            MAX_BYTES
        };
        let fetch = async {
            if let Some((tickets, post, client, rpc, transport)) = &self.channels {
                let fence_current = current.clone();
                let fence = move || {
                    anyhow::ensure!(fence_current(), "Moments Channels scope ended");
                    Ok(())
                };
                let limit = crate::channels_playback::MAX_BYTES;
                let video = crate::channels_playback::resolve_video(tickets, client, rpc, post, &fence)
                    .await
                    .map_err(classify_channels_resolve_error)?;
                let bytes = video
                    .fetch(limit, transport.http.as_ref(), |_, _| fence())
                    .await
                    .map_err(classify_channels_download_error)?;
                fence().map_err(|_| Failure::from(SessionError::Terminal))?;
                Ok::<_, Failure>(bytes)
            } else {
                Err(Failure::new("media_channels", "resolve"))
            }
        };
        if let Some((emoji, client, http)) = &self.comment_emoji {
            let fetch_emoji = fetch_comment_emoji(emoji, client, http.as_ref(), &current);
            let result = tokio::select! {
                reply = fetch_emoji => reply?,
                () = async { while current() { tokio::time::sleep(std::time::Duration::from_millis(60)).await; } } => return Err(SessionError::Terminal.into()),
            };
            if !current() {
                return Err(SessionError::Terminal.into());
            }
            return Ok(result);
        }
        let read = async {
            if self.channels.is_some() {
                tokio::time::timeout(std::time::Duration::from_secs(90), fetch)
                    .await
                    .map_err(|_| Failure::new("media_transport", "body"))?
            } else if let Some(source) = &self.source {
                if let Some((cdn_src, target, rpc, transport, direct_cdn)) = &self.sns_cdn {
                    if let Some(bytes) = download_sns_cdn(
                        cdn_src,
                        *target,
                        rpc,
                        transport,
                        direct_cdn.as_ref(),
                        &self.lease,
                        &current,
                    )
                    .await?
                    {
                        return Ok(bytes);
                    }
                }
                crate::native_transport::moments_get(source, cap, &self.profile).await
            } else {
                Err(Failure::new("media_no_source", "url"))
            }
        };
        let bytes = tokio::select! {
            reply=read=>reply?,
            ()=async{while current(){tokio::time::sleep(std::time::Duration::from_millis(60)).await;}}=>return Err(SessionError::Terminal.into()),
        };
        if !current() {
            return Err(SessionError::Terminal.into());
        }
        let output = display(bytes, self.preview).ok_or_else(|| {
            let mut failure = Failure::from(SessionError::MediaFormat);
            failure.host = self
                .source
                .as_ref()
                .and_then(|s| wechat_ext_moments::media_url(s.url()).ok())
                .and_then(|u| u.domain().map(str::to_owned));
            failure
        })?;
        if !current() {
            return Err(SessionError::Terminal.into());
        }
        Ok(output)
    }

    pub async fn run_to_sink(
        &self,
        sink: &mut crate::attachment_sink::AttachmentSink,
        allowed: Arc<AtomicBool>,
        scope: Arc<AtomicBool>,
        transfer: Arc<AtomicBool>,
    ) -> Result<(u64, String, &'static str), Failure> {
        if let Some((tickets, post, client, rpc, transport)) = &self.channels {
            let lease = self.lease.clone();
            let current = move || {
                lease.current()
                    && allowed.load(Ordering::Acquire)
                    && scope.load(Ordering::Acquire)
                    && transfer.load(Ordering::Acquire)
            };
            if !current() {
                return Err(SessionError::Terminal.into());
            }
            let fence_current = current.clone();
            let fence = move || {
                anyhow::ensure!(fence_current(), "Moments Channels scope ended");
                Ok(())
            };
            let resolve = async {
                crate::channels_playback::resolve_video(tickets, client, rpc, post, &fence)
                    .await
                    .map_err(classify_channels_resolve_error)
            };
            let video = tokio::select! {
                res = tokio::time::timeout(std::time::Duration::from_secs(60), resolve) => {
                    res.map_err(|_| Failure::new("media_channels", "resolve"))??
                }
                () = async { while current() { tokio::time::sleep(std::time::Duration::from_millis(60)).await; } } => {
                    return Err(SessionError::Terminal.into());
                }
            };
            let std_file = sink
                .clone_std_file_for_streaming()
                .await
                .map_err(|_| Failure::from(SessionError::MediaStorage))?;
            let stream_fut = wechat_ext_compat::channels_ext::stream_channels_video_to_file_async(
                &video,
                crate::channels_playback::MAX_BYTES,
                transport.http.as_ref(),
                std_file,
                |_, _| fence(),
            );
            let outcome = tokio::select! {
                res = tokio::time::timeout(std::time::Duration::from_secs(300), stream_fut) => {
                    match res {
                        Ok(Ok(receipt)) => Ok(receipt),
                        Ok(Err(err)) => Err(classify_channels_download_error(err)),
                        Err(_) => Err(Failure::new("media_transport", "body")),
                    }
                }
                () = async { while current() { tokio::time::sleep(std::time::Duration::from_millis(60)).await; } } => {
                    Err(SessionError::Terminal.into())
                }
            };
            let (length, sha) = match outcome {
                Ok(receipt) if current() => receipt,
                Ok(_) => {
                    sink.discard().await;
                    return Err(SessionError::Terminal.into());
                }
                Err(err) => {
                    sink.discard().await;
                    return Err(err);
                }
            };
            if sink.confirm_streamed(length).await.is_err() {
                sink.discard().await;
                return Err(Failure::from(SessionError::MediaStorage));
            }
            return Ok((length, sha, "video"));
        }

        let (bytes, kind) = self
            .run(allowed.clone(), scope.clone(), transfer.clone())
            .await?;
        let receipt = crate::channels_playback::stage_verified(&bytes, sink, || {
            self.lease.current()
                && allowed.load(Ordering::Acquire)
                && scope.load(Ordering::Acquire)
                && transfer.load(Ordering::Acquire)
        })
        .await;
        if !(self.lease.current()
            && allowed.load(Ordering::Acquire)
            && scope.load(Ordering::Acquire)
            && transfer.load(Ordering::Acquire))
        {
            sink.discard().await;
            return Err(SessionError::Terminal.into());
        }
        let (length, sha) = receipt.map_err(|_| Failure::from(SessionError::MediaStorage))?;
        Ok((length, sha, kind))
    }
}

pub(crate) const MAX_BYTES: usize = 32 * 1024 * 1024;
pub(crate) const MAX_IMAGE_SOURCE: usize = 12 * 1024 * 1024;

fn classify_channels_resolve_error(error: anyhow::Error) -> Failure {
    let text = format!("{error:#}");
    if text.contains("channels_media_too_large") {
        Failure::new("media_limit", "limit")
    } else if text.contains("Moments Channels scope ended") {
        Failure::from(SessionError::Terminal)
    } else {
        Failure::new("media_channels", "resolve")
    }
}

fn classify_channels_download_error(error: anyhow::Error) -> Failure {
    let text = format!("{error:#}");
    if text.contains("Moments Channels scope ended") {
        Failure::from(SessionError::Terminal)
    } else if text.contains("channels_media_too_large") {
        Failure::new("media_limit", "limit")
    } else if error
        .downcast_ref::<crate::native_transport::EndpointError>()
        .is_some()
        || text.contains("DestinationNotAllowed")
        || text.contains("channels_video_endpoint_not_allowed")
    {
        Failure::new("not_approved", "route")
    } else {
        Failure::new("media_transport", "http")
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Input {
    pub account: String,
    pub generation: u64,
    pub post: String,
    pub version: String,
    pub index: u32,
    pub preview: bool,
    #[serde(default)]
    pub comment_index: Option<u32>,
    #[serde(default)]
    pub comment_kind: Option<String>,
}

fn decode_comment_emoji_bytes(bytes: Vec<u8>) -> Option<(Vec<u8>, &'static str)> {
    if bytes.starts_with(b"wxgf") {
        return display(bytes, true);
    }
    if crate::stickers::valid_image(&bytes, false) {
        return Some((bytes, "sticker"));
    }
    display(bytes, true)
}

const COMMENT_EMOJI_LIMIT: usize = 8 * 1024 * 1024;

fn decode_emoji_source(
    raw: Vec<u8>,
    key: Option<&str>,
    digest: Option<&str>,
) -> Result<(Vec<u8>, &'static str), crate::stickers::ReadError> {
    crate::stickers::decode_mobile_source(raw, key, digest, decode_comment_emoji_bytes)
}

async fn try_emoji_sources(
    emoji: &wechat_ext_moments::MomentCommentEmoji,
    http: &dyn wechat_protocol::transport::HttpTransport,
    current: &impl Fn() -> bool,
    attempts: &mut crate::stickers::SourceAttempts,
) -> Result<(Vec<u8>, &'static str), Failure> {
    use crate::stickers::{self, ReadError};
    use wechat_protocol::transport::{HttpMethod, HttpRequest};
    let id = wechat_protocol::StickerId::parse(&emoji.md5).ok();
    let digest = id.as_ref().map(wechat_protocol::StickerId::as_str);
    let key = emoji.aes_key();
    let mut last_error = Failure::new("media_no_source", "url");
    for (raw, key, expected) in [
        (emoji.url(), None, digest),
        (emoji.encrypt_url().filter(|_| key.is_some()), key, digest),
        (emoji.extern_url(), key, emoji.extern_md5()),
        (emoji.thumb_url(), None, None),
    ] {
        let Some(raw) = raw else { continue };
        if !current() {
            return Err(SessionError::Terminal.into());
        }
        let sticker = wechat_ext_compat::media_ext::validate_ios_sticker_url(raw);
        let standard = sticker.is_ok();
        let Ok(mut url) = sticker.or_else(|_| wechat_ext_moments::media_url(raw)) else {
            continue;
        };
        // Comments have no legacy plaintext authorization.
        if url.set_scheme("https").is_err() || !attempts.admit(url.as_str(), expected) {
            continue;
        }
        let host = url.host_str().map(str::to_owned);
        let result = if let (true, Some(id), None) = (standard, expected, key) {
            let bounded = stickers::BoundedRead {
                inner: http,
                exact_length: COMMENT_EMOJI_LIMIT,
            };
            stickers::PlainSticker::Saved {
                url: url.as_str(),
                id,
                compatibility_key: None,
            }
            .fetch(&bounded, current)
            .await
            .and_then(|bytes| {
                if bytes.starts_with(b"wxgf") {
                    display(bytes, true).ok_or(ReadError::Format)
                } else {
                    Ok((bytes, "sticker"))
                }
            })
        } else {
            // Non-sticker SNS hosts, encrypted copies and thumbnails are
            // outside fetch_sticker_original_async's contract.
            let response = http
                .send(HttpRequest {
                    method: HttpMethod::Get,
                    url,
                    headers: vec![("Accept-Encoding".into(), "identity".into())],
                    body: Vec::new(),
                    timeout: std::time::Duration::from_secs(20),
                    max_response_bytes: COMMENT_EMOJI_LIMIT,
                })
                .await;
            if !current() {
                return Err(SessionError::Terminal.into());
            }
            match response {
                Ok(response) if response.status != 200 => {
                    last_error = Failure::new("media_http", "http");
                    last_error.host = host;
                    last_error.http_status = Some(response.status);
                    continue;
                }
                Ok(response) => stickers::checked_body(response, COMMENT_EMOJI_LIMIT)
                    .and_then(|bytes| decode_emoji_source(bytes, key, expected)),
                Err(err) => Err(stickers::transport_error(&err)),
            }
        };
        if !current() {
            return Err(SessionError::Terminal.into());
        }
        match result {
            Ok(decoded) => return Ok(decoded),
            Err(ReadError::Cancelled) => return Err(SessionError::Terminal.into()),
            Err(err) => {
                attempts.integrity_failed |= err == ReadError::Integrity;
                last_error = match err {
                    ReadError::Integrity => Failure::new("media_decode", "integrity"),
                    ReadError::Format => Failure::new("media_decode", "decode"),
                    _ => Failure::new("media_transport", "connect"),
                };
                last_error.host = host;
            }
        }
    }
    Err(last_error)
}

async fn download_sns_cdn(
    cdn_src: &wechat_protocol::moments::SnsMediaSource,
    target: wechat_protocol::moments::SnsDownloadTarget,
    rpc: &Arc<wechat_ext_rpc::ExtensionRpcSession>,
    transport: &wechat_protocol::transport::ProtocolTransport,
    direct_cdn: Option<&Arc<AtomicBool>>,
    lease: &wechat_protocol::AccountLease,
    current: &(impl Fn() -> bool + Send + Sync),
) -> Result<Option<Vec<u8>>, Failure> {
    use wechat_protocol::moments::{self, SnsDownloadCarrier, SnsDownloadTarget};
    if !current() {
        return Err(SessionError::Terminal.into());
    }
    let fence = || {
        anyhow::ensure!(current(), "Moments CDN scope ended");
        Ok(())
    };
    let (scene, file_type) = if target == SnsDownloadTarget::VideoThumb {
        (150, 20205)
    } else {
        (moments::SNS_VIDEO_APP_TYPE, moments::SNS_VIDEO_FILE_TYPE)
    };
    let reply = rpc
        .cdn_bootstrap_guarded(
            |state, raw| {
                let routes = moments::decode_sns_cdn_routes(raw, state)?;
                if moments::sns_download_carrier(&routes, cdn_src, target)
                    != SnsDownloadCarrier::Cdn
                {
                    return Ok(None);
                }
                let config = wechat_ext_moments::decode_sns_download_cdn_config(
                    raw,
                    state,
                    wechat_ext_moments::SnsNormalCdnRoute {
                        app_protocol: 3,
                        scene,
                        file_type,
                        operation: 2,
                    },
                )?;
                Ok(Some((routes, config)))
            },
            &fence,
        )
        .await;
    if !current() {
        return Err(SessionError::Terminal.into());
    }
    let (routes, config) = match reply {
        Ok(Some(pair)) => pair,
        _ => return Ok(None),
    };
    let scope = direct_cdn.map(|allowed| {
        let lease = lease.clone();
        let allowed = allowed.clone();
        Arc::new(move || lease.current() && allowed.load(Ordering::Acquire))
            as crate::native_transport::CdnFence
    });
    let Ok(streams) =
        crate::native_transport::bind_sns_cdn_download_streams(&config, transport, scope)
    else {
        return Ok(None);
    };
    let cdn_fut = moments::download_sns_video_cdn(
        &routes,
        cdn_src,
        target,
        streams.as_ref(),
        transport.http.as_ref(),
        transport.clock.as_ref(),
    );
    let wait = std::time::Duration::from_secs(if target == SnsDownloadTarget::VideoThumb {
        30
    } else {
        120
    });
    match tokio::time::timeout(wait, cdn_fut).await {
        Ok(Ok((reply, _))) => Ok(reply.into_plain().ok()),
        _ => Ok(None),
    }
}

async fn fetch_comment_emoji(
    emoji: &wechat_ext_moments::MomentCommentEmoji,
    client: &wechat_protocol::NativeClient,
    http: &dyn wechat_protocol::transport::HttpTransport,
    current: &impl Fn() -> bool,
) -> Result<(Vec<u8>, &'static str), Failure> {
    let mut attempts = crate::stickers::SourceAttempts::default();
    let first_err = match try_emoji_sources(emoji, http, current, &mut attempts).await {
        Ok(result) => return Ok(result),
        Err(err) => err,
    };
    if !current() {
        return Err(SessionError::Terminal.into());
    }
    if wechat_protocol::StickerId::parse(&emoji.md5).is_ok() {
        let rows =
            crate::stickers::metadata(client, std::slice::from_ref(&emoji.md5), current).await;
        if !current() {
            return Err(SessionError::Terminal.into());
        }
        if let Some(meta) = rows.ok().and_then(|rows| rows.into_iter().next()) {
            let mut fresh = emoji.clone();
            if fresh.bind_metadata(&meta) {
                match try_emoji_sources(&fresh, http, current, &mut attempts).await {
                    Err(failure) if failure.code == "media_no_source" => {}
                    result => return result,
                }
            }
        }
    }
    Err(first_err)
}

/// Convert a bounded image to display JPEG, or retain a verified MP4. No
/// unverified remote locator or externally-referencing asset reaches Swift.
pub(crate) fn display(bytes: Vec<u8>, preview: bool) -> Option<(Vec<u8>, &'static str)> {
    use image::{ImageDecoder, ImageFormat};
    let max_bytes = if preview {
        MAX_BYTES
    } else {
        crate::channels_playback::MAX_BYTES
    };
    if bytes.is_empty() || bytes.len() > max_bytes {
        return None;
    }
    let image = if let Ok(
        format @ (ImageFormat::Jpeg | ImageFormat::Png | ImageFormat::WebP | ImageFormat::Gif),
    ) = image::guess_format(&bytes)
    {
        if bytes.len() > MAX_IMAGE_SOURCE {
            return None;
        }
        let mut reader = image::ImageReader::with_format(Cursor::new(&bytes), format);
        let mut limits = image::Limits::default();
        limits.max_image_width = Some(16384);
        limits.max_image_height = Some(16384);
        limits.max_alloc = Some(160 * 1024 * 1024);
        reader.limits(limits);
        let mut decoder = reader.into_decoder().ok()?;
        let (w, h) = decoder.dimensions();
        if w == 0 || h == 0 || u64::from(w) * u64::from(h) > 32_000_000 {
            return None;
        }
        let orientation = decoder
            .orientation()
            .unwrap_or(image::metadata::Orientation::NoTransforms);
        let mut image = image::DynamicImage::from_decoder(decoder).ok()?;
        image.apply_orientation(orientation);
        Some(image)
    } else if bytes.starts_with(b"wxgf") && bytes.len() <= MAX_IMAGE_SOURCE {
        #[cfg(any(target_os = "ios", all(target_os = "macos", test)))]
        {
            crate::pictures::decode_wxgf(&bytes)
        }
        #[cfg(not(any(target_os = "ios", all(target_os = "macos", test))))]
        {
            None
        }
    } else {
        None
    };
    if let Some(image) = image {
        for edge in if preview { [320, 256] } else { [1600, 1024] } {
            let image = image.thumbnail(edge, edge);
            let mut output = Vec::new();
            image::codecs::jpeg::JpegEncoder::new_with_quality(&mut output, 82)
                .encode_image(&image)
                .ok()?;
            if output.len() <= if preview { 192 * 1024 } else { 1024 * 1024 } {
                return Some((output, "image"));
            }
        }
        return None;
    }
    if !preview && wechat_media::inspect_video_container(&bytes).ok() == Some("video/mp4") {
        Some((bytes, "video"))
    } else {
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn moments_media_display_converts_supported_stills_and_bounds_preview() {
        use image::GenericImageView;
        for format in [
            image::ImageFormat::Png,
            image::ImageFormat::WebP,
            image::ImageFormat::Gif,
        ] {
            let image = image::DynamicImage::new_rgb8(900, 600);
            let mut bytes = Cursor::new(Vec::new());
            image.write_to(&mut bytes, format).unwrap();
            let (jpeg, kind) = display(bytes.into_inner(), true).unwrap();
            assert_eq!(kind, "image");
            assert!(jpeg.len() <= 192 * 1024);
            let decoded = image::load_from_memory(&jpeg).unwrap();
            let (w, h) = decoded.dimensions();
            assert!(w <= 320 && h <= 320);
        }
        assert!(display(vec![], false).is_none());
        assert!(display(b"<html>not media</html>".to_vec(), false).is_none());
    }
    #[test]
    fn moments_media_control_cannot_import_urls_or_truncate_indices() {
        let value = serde_json::json!({"account":"fixture","generation":1,"post":"100","version":"x","index":0,"preview":true,"url":"https://mmsns.qpic.cn/arbitrary"});
        assert!(serde_json::from_value::<Input>(value).is_err());
        let value = serde_json::json!({"account":"fixture","generation":1,"post":"100","version":"x","index":u64::MAX,"preview":true});
        assert!(serde_json::from_value::<Input>(value).is_err());
    }
    #[test]
    fn moments_media_movie_is_retained_only_for_explicit_open() {
        let bytes = include_bytes!(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../../../Fixtures/sample.mp4"
        ))
        .to_vec();
        assert!(display(bytes.clone(), true).is_none());
        let (result, kind) = display(bytes.clone(), false).unwrap();
        assert_eq!(kind, "video");
        assert_eq!(result, bytes);
    }
    #[test]
    fn moments_media_http_headers_use_session_profile_and_no_credentials() {
        let profile = HttpProfile {
            version: 0xF2745F1A,
            os: "fixture-os".into(),
        };
        let headers = profile.headers(7).unwrap();
        assert_eq!(
            headers,
            vec![
                ("Accept-Encoding".into(), "identity".into()),
                ("User-Agent".into(), "MicroMessenger Client".into()),
                ("C-Seq".into(), "7".into()),
                ("X-TaskId".into(), "7".into()),
                ("X-Client-Os".into(), "fixture-os".into()),
                ("X-Client-Version".into(), "F2745F1A".into()),
            ]
        );
        assert!(profile.headers(0).is_none());
        for os in ["", "bad\r\nCookie: secret", "非法"] {
            assert!(HttpProfile {
                version: 1,
                os: os.into()
            }
            .headers(1)
            .is_none());
        }
    }
    #[test]
    fn moments_media_wxgf_reuses_native_still_decoder_and_rejects_malformed_data() {
        let bytes = include_bytes!("../../../../Fixtures/static.wxgf").to_vec();
        for preview in [true, false] {
            let (jpeg, kind) = display(bytes.clone(), preview).unwrap();
            assert_eq!(kind, "image");
            assert!(image::load_from_memory(&jpeg).is_ok());
        }
        assert!(display(b"wxgf-invalid".to_vec(), true).is_none());
    }
    #[test]
    fn moments_sns_parameters_and_decryption_feed_verified_image_and_video_display() {
        let xml = r#"<TimeLineObject><ContentObject><mediaList><media><type>6</type><enc key="1">1</enc><url>https://shzjwxsns.video.qq.com/fixture.mp4</url></media></mediaList></ContentObject></TimeLineObject>"#;
        let raw = wechat_protocol::protobuf::message(&[
            wechat_protocol::protobuf::uint(1, 100),
            wechat_protocol::protobuf::bytes(2, b"fixture_publisher"),
            wechat_protocol::protobuf::bytes(5, &wechat_protocol::protobuf::buffer(xml.as_bytes())),
        ])
        .unwrap();
        let post = wechat_ext_moments::decode_post(&raw, "fixture_self").unwrap();
        let source = post.media[0].material(false).unwrap();
        let original = include_bytes!(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../../../Fixtures/sample.mp4"
        ))
        .to_vec();
        for full in [false, true] {
            let mut cipher = original.clone();
            let count = if full {
                cipher.len()
            } else {
                cipher.len().min(1024)
            };
            wechat_ext_moments::crypto_helpers::sns_xor(&mut cipher[..count], 1);
            source
                .decode(&mut cipher, full, (!full).then_some(count))
                .unwrap();
            assert_eq!(cipher, original);
            assert!(display(cipher.clone(), true).is_none());
            let (video, kind) = display(cipher, false).unwrap();
            assert_eq!(kind, "video");
            assert_eq!(video, original);
        }
        let image = image::DynamicImage::new_rgb8(30, 20);
        let mut plain = Cursor::new(Vec::new());
        image.write_to(&mut plain, image::ImageFormat::Png).unwrap();
        let plain = plain.into_inner();
        let mut cipher = plain.clone();
        wechat_ext_moments::crypto_helpers::sns_xor(&mut cipher, 1);
        source.decode(&mut cipher, true, None).unwrap();
        assert_eq!(cipher, plain);
        assert_eq!(display(cipher, true).unwrap().1, "image");
    }

    #[test]
    fn comment_emoji_skips_undecodable_wxgf_and_falls_back_to_plain_or_thumb() {
        assert!(decode_comment_emoji_bytes(b"wxgf-invalid-or-animated".to_vec()).is_none());

        let still_wxgf = include_bytes!("../../../../Fixtures/static.wxgf").to_vec();
        let (jpeg, kind) = decode_comment_emoji_bytes(still_wxgf).unwrap();
        assert_eq!(kind, "image");
        assert!(image::load_from_memory(&jpeg).is_ok());

        let img = image::DynamicImage::new_rgb8(16, 16);
        let mut png = Cursor::new(Vec::new());
        img.write_to(&mut png, image::ImageFormat::Png).unwrap();
        let png = png.into_inner();
        let (out, kind) = decode_comment_emoji_bytes(png.clone()).unwrap();
        assert_eq!(kind, "sticker");
        assert_eq!(out, png);
    }

    #[test]
    fn comment_emoji_verified_read_is_bounded_https_and_revocable() {
        use wechat_protocol::transport::{
            HttpRequest, HttpResponse, HttpTransport, TransportFuture,
        };
        struct Reply {
            calls: std::sync::atomic::AtomicUsize,
            data: Vec<u8>,
        }
        impl HttpTransport for Reply {
            fn send<'a>(
                &'a self,
                request: HttpRequest,
            ) -> TransportFuture<'a, anyhow::Result<HttpResponse>> {
                assert_eq!(request.url.scheme(), "https");
                assert_eq!(request.url.path(), "/original");
                assert_eq!(request.max_response_bytes, COMMENT_EMOJI_LIMIT);
                self.calls.fetch_add(1, Ordering::SeqCst);
                Box::pin(async move {
                    Ok(HttpResponse {
                        status: 200,
                        headers: vec![],
                        body: self.data.clone(),
                    })
                })
            }
        }
        let http = Reply {
            calls: Default::default(),
            data: crate::stickers::builtin(0).unwrap().to_vec(),
        };
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_time()
            .build()
            .unwrap();
        let make = |id: String| {
            let mut emoji: wechat_ext_moments::MomentCommentEmoji =
                serde_json::from_value(serde_json::json!({"index":0,"md5":id,"available":true}))
                    .unwrap();
            assert!(emoji.bind_metadata(
                &wechat_protocol::custom_stickers::CustomStickerMetadata {
                    id,
                    original_url: Some("http://wxapp.tc.qq.com/original".into()),
                    thumbnail_url: Some("https://wxapp.tc.qq.com/thumb".into()),
                    raw: vec![],
                }
            ));
            emoji
        };
        let wrong = make("0123456789abcdef0123456789abcdef".into());
        let mut attempts = Default::default();
        let error = rt
            .block_on(try_emoji_sources(&wrong, &http, &|| true, &mut attempts))
            .unwrap_err();
        assert_eq!(error.stage, "integrity");
        assert_eq!(http.calls.load(Ordering::SeqCst), 1);
        assert!(rt
            .block_on(try_emoji_sources(&wrong, &http, &|| true, &mut attempts))
            .is_err());
        assert_eq!(http.calls.load(Ordering::SeqCst), 1);
        let ok = make(crate::stickers::digest(&http.data));
        let result = rt
            .block_on(try_emoji_sources(
                &ok,
                &http,
                &|| true,
                &mut Default::default(),
            ))
            .unwrap();
        assert_eq!(result.0, http.data);
        let revoked = || http.calls.load(Ordering::SeqCst) < 3;
        let error = rt
            .block_on(try_emoji_sources(
                &ok,
                &http,
                &revoked,
                &mut Default::default(),
            ))
            .unwrap_err();
        assert_eq!(error.code, "cancelled");
        assert_eq!(http.calls.load(Ordering::SeqCst), 3);
    }

    #[test]
    fn comment_emoji_aes_decrypt_supports_zero_iv_and_ecb() {
        use aes::cipher::{
            block_padding::Pkcs7, BlockEncrypt, BlockEncryptMut, KeyInit, KeyIvInit,
        };

        let img = image::DynamicImage::new_rgb8(16, 16);
        let mut png = Cursor::new(Vec::new());
        img.write_to(&mut png, image::ImageFormat::Png).unwrap();
        let plain = png.into_inner();

        let key_hex = "000102030405060708090a0b0c0d0e0f";
        let key: [u8; 16] = [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15];

        // 1. Zero-IV CBC
        type Aes128CbcEnc = cbc::Encryptor<aes::Aes128>;
        let unsupported = b"authenticated but not an image";
        let encrypted = wechat_protocol::crypto::cbc_encrypt(unsupported, &key).unwrap();
        assert_eq!(
            decode_emoji_source(
                encrypted,
                Some(key_hex),
                Some(&crate::stickers::digest(unsupported))
            ),
            Err(crate::stickers::ReadError::Format)
        );

        let cbc_zero = Aes128CbcEnc::new_from_slices(&key, &[0u8; 16])
            .unwrap()
            .encrypt_padded_vec_mut::<Pkcs7>(&plain);
        let (dec_cbc, kind_cbc) = decode_emoji_source(
            cbc_zero.clone(),
            Some(key_hex),
            Some(&crate::stickers::digest(&plain)),
        )
        .unwrap();
        assert_eq!(kind_cbc, "sticker");
        assert_eq!(dec_cbc, plain);
        assert_eq!(
            decode_emoji_source(
                cbc_zero,
                Some(key_hex),
                Some("0123456789abcdef0123456789abcdef")
            ),
            Err(crate::stickers::ReadError::Integrity)
        );

        // 2. ECB with PKCS7 padding
        let pad = 16 - (plain.len() % 16);
        let mut ecb_buf = plain.clone();
        ecb_buf.resize(plain.len() + pad, pad as u8);
        let cipher = aes::Aes128::new_from_slice(&key).unwrap();
        for chunk in ecb_buf.as_chunks_mut::<16>().0 {
            cipher.encrypt_block(aes::Block::from_mut_slice(chunk));
        }
        let (dec_ecb, kind_ecb) = decode_emoji_source(ecb_buf, Some(key_hex), None).unwrap();
        assert_eq!(kind_ecb, "sticker");
        assert_eq!(dec_ecb, plain);
    }
}
