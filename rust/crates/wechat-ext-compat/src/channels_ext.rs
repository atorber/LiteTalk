//! Channels `finderFeed` extraction helper built on upstream `ChannelsPost`.

use wechat_protocol::ChannelsPost;

/// Select a single-video post from a received `finderFeed` XML node.
pub fn from_video_feed(finder: roxmltree::Node<'_, '_>) -> Option<ChannelsPost> {
    fn child<'a, 'input>(
        node: roxmltree::Node<'a, 'input>,
        name: &str,
    ) -> Option<roxmltree::Node<'a, 'input>> {
        let mut found = node
            .children()
            .filter(|node| node.is_element() && node.tag_name().name() == name);
        let first = found.next()?;
        (found.next().is_none() && first.tag_name().namespace().is_none()).then_some(first)
    }
    fn field(node: roxmltree::Node<'_, '_>, name: &str, max: usize) -> Option<String> {
        let leaf = child(node, name)?;
        if leaf.children().any(|node| node.is_element()) {
            return None;
        }
        let contents: String = leaf
            .children()
            .filter(|n| n.is_text())
            .filter_map(|n| n.text())
            .collect();
        let value = contents.trim();
        (!value.is_empty() && value.len() <= max && !value.chars().any(char::is_control))
            .then(|| value.to_owned())
    }
    if !finder.is_element()
        || finder.tag_name().namespace().is_some()
        || finder.tag_name().name() != "finderFeed"
    {
        return None;
    }
    let media = child(child(finder, "mediaList")?, "media")?;
    if field(finder, "feedType", 20)?.parse::<u64>().ok()? != 4
        || field(finder, "mediaCount", 20)?.parse::<u64>().ok()? != 1
        || field(media, "mediaType", 20)?.parse::<u64>().ok()? != 4
    {
        return None;
    }
    let id = field(finder, "objectId", 20)?;
    let object_id = id.parse::<u64>().ok()?;
    if object_id == 0 || object_id.to_string() != id {
        return None;
    }
    let post = ChannelsPost {
        object_id,
        nonce: field(finder, "objectNonceId", 256)?,
    };
    post.nonce_number().ok()?;
    Some(post)
}

use anyhow::{bail, ensure, Result};
use std::borrow::Cow;
use std::time::Duration;
use wechat_ext_rpc::ExtensionRpcSession;
use wechat_media::channels::{apply_channels_prefix, channels_prefix_keystream};
use wechat_protocol::protobuf as p;
use wechat_protocol::transport::{
    HttpBodySink, HttpMethod, HttpRequest, HttpResponseHead, HttpTransport,
};
use wechat_protocol::wire;
use zeroize::Zeroizing;

const H5_AUTH_CGI: u16 = 5805;
const H5_AUTH_PATH: &str = "/cgi-bin/micromsg-bin/h5auth";
const H5_AUTH_CONTEXT: u64 = 0xe100_1000;
const PAGE_CGI: u16 = 233;
const PAGE_PATH: &str = "/cgi-bin/micromsg-bin/geta8key";
const TRANSFER_CGI: u16 = 6673;
const TRANSFER_PATH: &str = "/cgi-bin/micromsg-bin/transfer/h5exttransfer";
const TRANSFER_SCOPE: &str = "finderLive";
const TRANSFER_CONTROL: u64 = 400;
const DETAIL_ROUTE: &str = "/cgi-bin/micromsg-bin/pc_findergetcommentdetail";
const DETAIL_COMMAND: u64 = 5259;
const MAX_CREDENTIAL_TEXT: usize = 8192;
const MAX_DETAIL_JSON: usize = 4 * 1024 * 1024;
const USER_AGENT: &str = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Safari/537.36 MicroMessenger";
const REFERER: &str = "https://channels.weixin.qq.com/";

pub struct LenientChannelsMedia {
    pub url: url::Url,
    pub decode_key: u64,
    pub file_size: Option<u64>,
}

fn bytes_field(fields: &[p::Field], number: u32) -> Option<&[u8]> {
    fields
        .iter()
        .find_map(|f| match (f.number == number, &f.value) {
            (true, p::Value::Bytes(v)) => Some(v.as_slice()),
            _ => None,
        })
}

fn json_u64(value: &serde_json::Value) -> Option<u64> {
    match value {
        serde_json::Value::Number(n) => n.as_u64(),
        serde_json::Value::String(s) if !s.trim().is_empty() => s.trim().parse().ok(),
        _ => None,
    }
}

fn clean_str<'a>(obj: &'a serde_json::Value, key: &str) -> Option<&'a str> {
    obj.get(key)
        .and_then(serde_json::Value::as_str)
        .map(str::trim)
        .filter(|s| {
            !s.is_empty() && s.len() <= MAX_CREDENTIAL_TEXT && !s.chars().any(char::is_control)
        })
}

pub fn normalize_channels_video_url(raw_url: &str, token: &str) -> Result<url::Url> {
    let mut address = url::Url::parse(&format!("{raw_url}{token}"))
        .map_err(|_| anyhow::anyhow!("channels_unsupported_media"))?;
    ensure!(
        matches!(address.scheme(), "http" | "https")
            && address.username().is_empty()
            && address.password().is_none()
            && address.port().is_none()
            && address.fragment().is_none(),
        "channels_unsupported_media"
    );
    match address.host_str() {
        Some("wxapp.tc.qq.com") => address
            .set_host(Some("finder.video.qq.com"))
            .map_err(|_| anyhow::anyhow!("channels_unsupported_media"))?,
        Some(host)
            if host == "finder.video.qq.com"
                || host.ends_with(".video.qq.com")
                || host.ends_with(".tc.qq.com") => {}
        _ => bail!("channels_unsupported_media"),
    }
    address
        .set_scheme("https")
        .map_err(|_| anyhow::anyhow!("channels_unsupported_media"))?;
    Ok(address)
}

pub fn parse_lenient_detail(
    json: &[u8],
    post: &ChannelsPost,
    max_bytes: usize,
) -> Result<LenientChannelsMedia> {
    let reply: serde_json::Value =
        serde_json::from_slice(json).map_err(|_| anyhow::anyhow!("channels_detail_unreadable"))?;
    let ret = reply
        .pointer("/BaseResponse/Ret")
        .or_else(|| reply.pointer("/base_response/ret"))
        .and_then(serde_json::Value::as_i64)
        .unwrap_or(0);
    ensure!(ret == 0, "channels_post_unavailable");
    let object = reply
        .get("object")
        .filter(|o| o.is_object())
        .ok_or_else(|| anyhow::anyhow!("channels_post_unavailable"))?;
    if let Some(id) = object.get("id").and_then(json_u64) {
        ensure!(id == post.object_id, "channels_unsupported_media");
    }
    let media = object
        .pointer("/object_desc/media")
        .and_then(serde_json::Value::as_array)
        .ok_or_else(|| anyhow::anyhow!("channels_unsupported_media"))?;
    let entry = media
        .iter()
        .find(|m| m.get("mediaType").and_then(json_u64) == Some(4) && clean_str(m, "url").is_some())
        .or_else(|| media.iter().find(|m| clean_str(m, "url").is_some()))
        .ok_or_else(|| anyhow::anyhow!("channels_unsupported_media"))?;

    let cap = max_bytes as u64;
    let primary_size = entry
        .get("file_size")
        .and_then(json_u64)
        .or_else(|| entry.get("cdn_file_size").and_then(json_u64))
        .filter(|n| *n > 0);

    let parse_decode_key = |node: &serde_json::Value| -> u64 {
        match node.get("decode_key") {
            Some(v) => json_u64(v).unwrap_or(0),
            None => 0,
        }
    };

    if primary_size.is_some_and(|sz| sz > cap) {
        let primary_normalized = clean_str(entry, "url").and_then(|raw| {
            normalize_channels_video_url(raw, clean_str(entry, "url_token").unwrap_or("")).ok()
        });
        if let Some(specs) = entry.get("spec").and_then(serde_json::Value::as_array) {
            let mut best: Option<(u64, url::Url, u64)> = None;
            for spec in specs {
                let parsed = if let Some(s_url) = clean_str(spec, "url") {
                    let s_token = clean_str(spec, "url_token").unwrap_or("");
                    let Ok(u) = normalize_channels_video_url(s_url, s_token) else {
                        continue;
                    };
                    u
                } else if let (Some(fmt), Some(base)) =
                    (clean_str(spec, "file_format"), primary_normalized.as_ref())
                {
                    let mut u = base.clone();
                    let pairs: Vec<(String, String)> = u
                        .query_pairs()
                        .filter(|(k, _)| k != "spec")
                        .map(|(k, v)| (k.into_owned(), v.into_owned()))
                        .collect();
                    u.query_pairs_mut()
                        .clear()
                        .extend_pairs(pairs)
                        .append_pair("spec", fmt);
                    u
                } else {
                    continue;
                };
                let sz = spec
                    .get("file_size")
                    .and_then(json_u64)
                    .or_else(|| spec.get("cdn_file_size").and_then(json_u64))
                    .unwrap_or(0);
                if sz == 0 || sz > cap {
                    continue;
                }
                let dk = spec
                    .get("decode_key")
                    .and_then(json_u64)
                    .unwrap_or_else(|| parse_decode_key(entry));
                if best.as_ref().is_none_or(|(best_sz, _, _)| sz > *best_sz) {
                    best = Some((sz, parsed, dk));
                }
            }
            if let Some((sz, url, decode_key)) = best {
                return Ok(LenientChannelsMedia {
                    url,
                    decode_key,
                    file_size: Some(sz),
                });
            }
        }
        bail!("channels_media_too_large");
    }

    let raw_url =
        clean_str(entry, "url").ok_or_else(|| anyhow::anyhow!("channels_unsupported_media"))?;
    let token = clean_str(entry, "url_token").unwrap_or("");
    let url = normalize_channels_video_url(raw_url, token)?;
    let decode_key = parse_decode_key(entry);
    Ok(LenientChannelsMedia {
        url,
        decode_key,
        file_size: primary_size,
    })
}

pub async fn resolve_channels_media_lenient<F>(
    rpc: &ExtensionRpcSession,
    post: &ChannelsPost,
    max_bytes: usize,
    fence: F,
) -> Result<LenientChannelsMedia>
where
    F: Fn() -> Result<()>,
{
    fence()?;
    let ticket: Zeroizing<Vec<u8>> = rpc
        .call_cgi_guarded(
            |state| {
                state.validate()?;
                let body = p::message(&[
                    p::bytes(1, &wire::base_request(&state.device, state.uin, 0)?),
                    p::uint(2, H5_AUTH_CONTEXT),
                ])?;
                Ok((H5_AUTH_CGI, Cow::Borrowed(H5_AUTH_PATH), body))
            },
            |_state, reply| {
                let fields = p::decode(reply)?;
                let code = p::base_code(&fields)?;
                ensure!(code == 0, "channels_auth_rejected_{code}");
                let t = bytes_field(&fields, 2)
                    .filter(|v| !v.is_empty() && v.len() <= MAX_CREDENTIAL_TEXT)
                    .ok_or_else(|| anyhow::anyhow!("channels_ticket_unreadable"))?;
                Ok(Zeroizing::new(t.to_vec()))
            },
            &fence,
        )
        .await?;

    fence()?;
    let page_url = post.page_url()?;
    let page: Zeroizing<Vec<u8>> = rpc
        .call_cgi_guarded(
            |state| {
                state.validate()?;
                let body = p::message(&[
                    p::bytes(1, &wire::base_request(&state.device, state.uin, 0)?),
                    p::uint(2, 2),
                    p::bytes(7, &p::message(&[p::bytes(1, page_url.as_bytes())])?),
                    p::uint(10, 7),
                    p::uint(14, 0),
                    p::uint(16, 0),
                    p::uint(18, 0),
                    p::uint(19, 0),
                    p::uint(20, u64::from(state.uin)),
                    p::uint(33, 0),
                    p::uint(34, 0),
                    p::bytes(39, b"en_US"),
                ])?;
                Ok((PAGE_CGI, Cow::Borrowed(PAGE_PATH), body))
            },
            |_state, reply| {
                let fields = p::decode(reply)?;
                let code = p::base_code(&fields)?;
                ensure!(code == 0, "channels_page_rejected_{code}");
                let page_bytes = bytes_field(&fields, 2)
                    .filter(|v| !v.is_empty() && v.len() <= MAX_CREDENTIAL_TEXT)
                    .ok_or_else(|| anyhow::anyhow!("channels_page_unreadable"))?;
                Ok(Zeroizing::new(page_bytes.to_vec()))
            },
            &fence,
        )
        .await?;

    fence()?;
    let millis = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_err(|_| anyhow::anyhow!("channels_unsupported_media"))?
        .as_millis() as u64;
    let request_id = millis.saturating_mul(1_000_000).saturating_add(123_456);
    let detail_json = Zeroizing::new(
        serde_json::json!({
            "direction": 2,
            "finder_basereq": {
                "ctx_info": {"client_report_buff": "{\"entranceId\":\"1002\"}"},
                "expt_flag": 1,
                "request_id": request_id.to_string(),
                "scene": 140,
            },
            "identity_scene": 2,
            "last_buffer": "",
            "need_object": 1,
            "object_nonce_id": post.nonce_number()?.to_string(),
            "objectid": post.object_id.to_string(),
            "platform_scene": 2,
            "pull_scene": 6,
            "scene": 146,
            "tolang": "en",
        })
        .to_string(),
    );

    let json_bytes: Zeroizing<Vec<u8>> = rpc
        .call_cgi_guarded(
            |state| {
                state.validate()?;
                let inner = p::message(&[
                    p::bytes(1, DETAIL_ROUTE.as_bytes()),
                    p::bytes(2, detail_json.as_bytes()),
                    p::uint(3, DETAIL_COMMAND),
                ])?;
                let body = p::message(&[
                    p::bytes(1, &wire::base_request(&state.device, state.uin, 0)?),
                    p::bytes(2, &inner),
                    p::bytes(3, &ticket),
                    p::bytes(5, &page),
                    p::uint(6, TRANSFER_CONTROL),
                    p::bytes(7, TRANSFER_SCOPE.as_bytes()),
                    p::uint(10, 0),
                ])?;
                Ok((TRANSFER_CGI, Cow::Borrowed(TRANSFER_PATH), body))
            },
            |_state, reply| {
                let fields = p::decode(reply)?;
                let code = p::base_code(&fields)?;
                ensure!(code == 0, "channels_transfer_rejected_{code}");
                let inner = bytes_field(&fields, 2)
                    .and_then(|b| p::decode(b).ok())
                    .ok_or_else(|| anyhow::anyhow!("channels_detail_unreadable"))?;
                let json = bytes_field(&inner, 3)
                    .filter(|j| j.len() <= MAX_DETAIL_JSON)
                    .ok_or_else(|| anyhow::anyhow!("channels_detail_unreadable"))?;
                Ok(Zeroizing::new(json.to_vec()))
            },
            fence,
        )
        .await?;

    parse_lenient_detail(&json_bytes, post, max_bytes)
}

struct LenientChannelsSink {
    cap: u64,
    stream: wechat_media::channels::ChannelsPrefixStream,
    bytes: Vec<u8>,
    total: Option<u64>,
}

impl HttpBodySink for LenientChannelsSink {
    fn head(&mut self, head: &HttpResponseHead) -> Result<()> {
        ensure!(head.status == 200, "CDN HTTP status {}", head.status);
        ensure!(
            head.header_values("x-errno")
                .into_iter()
                .all(|e| e.trim() == "0"),
            "channels_download_failed"
        );
        if let Some(len) = head
            .header("content-length")
            .and_then(|v| v.trim().parse::<u64>().ok())
        {
            ensure!(len > 0 && len <= self.cap, "channels_media_too_large");
            self.total = Some(len);
        }
        Ok(())
    }

    fn chunk(&mut self, chunk: &[u8]) -> Result<()> {
        let next = (self.bytes.len() as u64)
            .checked_add(chunk.len() as u64)
            .filter(|n| *n <= self.cap)
            .ok_or_else(|| anyhow::anyhow!("channels_media_too_large"))?;
        if let Some(total) = self.total {
            ensure!(next <= total, "channels_integrity_failed");
        }
        let start = self.bytes.len();
        self.bytes.extend_from_slice(chunk);
        apply_channels_prefix(&mut self.bytes[start..], start as u64, &self.stream);
        Ok(())
    }
}

pub async fn fetch_lenient_channels_video_async(
    media: &LenientChannelsMedia,
    max_bytes: usize,
    http: &dyn HttpTransport,
    mut progress: impl FnMut(u64, Option<u64>) -> Result<()>,
) -> Result<Vec<u8>> {
    let cap = max_bytes as u64;
    if let Some(sz) = media.file_size {
        ensure!(sz <= cap, "channels_media_too_large");
    }
    progress(0, media.file_size)?;
    let mut sink = LenientChannelsSink {
        cap,
        stream: channels_prefix_keystream(media.decode_key),
        bytes: Vec::new(),
        total: None,
    };
    let request = HttpRequest {
        method: HttpMethod::Get,
        url: media.url.clone(),
        headers: vec![
            ("Accept-Encoding".into(), "identity".into()),
            ("User-Agent".into(), USER_AGENT.into()),
            ("Referer".into(), REFERER.into()),
        ],
        body: Vec::new(),
        timeout: Duration::from_secs(90),
        max_response_bytes: max_bytes,
    };
    let _head = http.send_streaming(request, &mut sink).await?;
    ensure!(!sink.bytes.is_empty(), "channels_integrity_failed");
    if let Some(total) = sink.total {
        ensure!(
            sink.bytes.len() as u64 == total,
            "channels_integrity_failed"
        );
    }
    progress(sink.bytes.len() as u64, sink.total)?;
    Ok(sink.bytes)
}

struct StreamingFileChannelsSink {
    cap: u64,
    stream: wechat_media::channels::ChannelsPrefixStream,
    writer: std::io::BufWriter<std::fs::File>,
    digest: sha2::Sha256,
    written: u64,
    total: Option<u64>,
}

impl HttpBodySink for StreamingFileChannelsSink {
    fn head(&mut self, head: &HttpResponseHead) -> Result<()> {
        ensure!(head.status == 200, "CDN HTTP status {}", head.status);
        ensure!(
            head.header_values("x-errno")
                .into_iter()
                .all(|e| e.trim() == "0"),
            "channels_download_failed"
        );
        if let Some(len) = head
            .header("content-length")
            .and_then(|v| v.trim().parse::<u64>().ok())
        {
            ensure!(len > 0 && len <= self.cap, "channels_media_too_large");
            self.total = Some(len);
        }
        Ok(())
    }

    fn chunk(&mut self, chunk: &[u8]) -> Result<()> {
        use sha2::Digest;
        use std::io::Write;
        let next = self
            .written
            .checked_add(chunk.len() as u64)
            .filter(|n| *n <= self.cap)
            .ok_or_else(|| anyhow::anyhow!("channels_media_too_large"))?;
        if let Some(total) = self.total {
            ensure!(next <= total, "channels_integrity_failed");
        }
        if !chunk.is_empty() {
            if self.written < (128 * 1024) as u64 {
                let mut decoded = chunk.to_vec();
                apply_channels_prefix(&mut decoded, self.written, &self.stream);
                self.writer.write_all(&decoded)?;
                self.digest.update(&decoded);
            } else {
                self.writer.write_all(chunk)?;
                self.digest.update(chunk);
            }
            self.written = next;
        }
        Ok(())
    }
}

pub async fn stream_channels_video_to_file_async(
    url: &url::Url,
    decode_key: u64,
    advertised_size: Option<u64>,
    max_bytes: usize,
    http: &dyn HttpTransport,
    file: std::fs::File,
    mut progress: impl FnMut(u64, Option<u64>) -> Result<()>,
) -> Result<(u64, String)> {
    use sha2::Digest;
    use std::io::{Seek, SeekFrom, Write};

    let cap = max_bytes as u64;
    if let Some(sz) = advertised_size {
        ensure!(sz <= cap, "channels_media_too_large");
    }
    progress(0, advertised_size)?;
    let mut sink = StreamingFileChannelsSink {
        cap,
        stream: channels_prefix_keystream(decode_key),
        writer: std::io::BufWriter::with_capacity(256 * 1024, file),
        digest: sha2::Sha256::new(),
        written: 0,
        total: None,
    };
    let request = HttpRequest {
        method: HttpMethod::Get,
        url: url.clone(),
        headers: vec![
            ("Accept-Encoding".into(), "identity".into()),
            ("User-Agent".into(), USER_AGENT.into()),
            ("Referer".into(), REFERER.into()),
        ],
        body: Vec::new(),
        timeout: Duration::from_secs(300),
        max_response_bytes: max_bytes,
    };
    let _head = http.send_streaming(request, &mut sink).await?;
    ensure!(sink.written > 0, "channels_integrity_failed");
    if let Some(total) = sink.total {
        ensure!(sink.written == total, "channels_integrity_failed");
    }
    sink.writer.flush()?;
    let mut file = sink
        .writer
        .into_inner()
        .map_err(|e| anyhow::anyhow!("channels_storage_flush_failed: {}", e.error()))?;
    file.sync_all()?;
    file.seek(SeekFrom::Start(0))?;
    let written = sink.written;
    let kind = wechat_media::inspect_video_reader(&mut file, written)?;
    ensure!(kind == "video/mp4", "channels_integrity_failed");
    progress(written, sink.total)?;
    Ok((written, format!("{:x}", sink.digest.finalize())))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn lenient_detail_handles_missing_decode_key_multi_media_and_spec_fallback() {
        let post = ChannelsPost {
            object_id: 42,
            nonce: "12345_0_x".into(),
        };
        let json = serde_json::json!({
            "BaseResponse": {"Ret": 0},
            "object": {
                "id": "42",
                "object_desc": {
                    "media": [
                        {"mediaType": 2, "url": "https://wxapp.tc.qq.com/img"},
                        {
                            "mediaType": 4,
                            "url": "https://wxapp.tc.qq.com/hd.mp4",
                            "url_token": "?token=hd",
                            "decode_key": "",
                            "file_size": 200_000_000u64,
                            "spec": [
                                {
                                    "url": "https://wxapp.tc.qq.com/sd.mp4",
                                    "url_token": "?token=sd",
                                    "file_size": 12_000_000u64
                                }
                            ]
                        }
                    ]
                }
            }
        });
        let media = parse_lenient_detail(json.to_string().as_bytes(), &post, 128 * 1024 * 1024)
            .expect("should select spec fitting cap");
        assert_eq!(
            media.url.as_str(),
            "https://finder.video.qq.com/sd.mp4?token=sd"
        );
        assert_eq!(media.decode_key, 0);
        assert_eq!(media.file_size, Some(12_000_000));
    }

    #[test]
    fn lenient_detail_handles_file_format_spec_without_url() {
        let post = ChannelsPost {
            object_id: 77,
            nonce: "54321_0_y".into(),
        };
        let json = serde_json::json!({
            "BaseResponse": {"Ret": 0},
            "object": {
                "id": "77",
                "object_desc": {
                    "media": [
                        {
                            "mediaType": 4,
                            "url": "https://wxapp.tc.qq.com/251/20302/stodownload?encfilekey=abc",
                            "url_token": "&token=xyz",
                            "decode_key": 0,
                            "file_size": 600_000_000u64,
                            "spec": [
                                {
                                    "file_format": "xWT111",
                                    "file_size": 45_000_000u64
                                }
                            ]
                        }
                    ]
                }
            }
        });
        let media = parse_lenient_detail(json.to_string().as_bytes(), &post, 512 * 1024 * 1024)
            .expect("should select file_format spec fitting cap");
        assert_eq!(
            media.url.as_str(),
            "https://finder.video.qq.com/251/20302/stodownload?encfilekey=abc&token=xyz&spec=xWT111"
        );
        assert_eq!(media.file_size, Some(45_000_000));
    }

    #[test]
    fn stream_channels_video_to_file_decodes_prefix_and_verifies_mp4() {
        use sha2::{Digest, Sha256};
        use wechat_protocol::transport::{HttpResponseHead, TransportFuture};

        struct FakeHttp(Vec<u8>);
        impl HttpTransport for FakeHttp {
            fn send<'a>(
                &'a self,
                _request: HttpRequest,
            ) -> TransportFuture<'a, Result<wechat_protocol::transport::HttpResponse>> {
                unreachable!()
            }
            fn send_streaming<'a>(
                &'a self,
                _request: HttpRequest,
                sink: &'a mut dyn HttpBodySink,
            ) -> TransportFuture<'a, Result<HttpResponseHead>> {
                Box::pin(async move {
                    let head = HttpResponseHead {
                        status: 200,
                        headers: vec![("Content-Length".into(), self.0.len().to_string())],
                    };
                    sink.head(&head)?;
                    for chunk in self.0.chunks(1024) {
                        sink.chunk(chunk)?;
                    }
                    Ok(head)
                })
            }
        }

        let plain = include_bytes!("../../../../Fixtures/sample.mp4").to_vec();
        let expected_sha = format!("{:x}", Sha256::digest(&plain));

        let decode_key = 987_654_321u64;
        let stream = channels_prefix_keystream(decode_key);
        let mut encoded = plain.clone();
        apply_channels_prefix(&mut encoded, 0, &stream);

        let dir = std::env::temp_dir();
        let path = dir.join(format!("channels_stream_test_{}.mp4", std::process::id()));
        let file = std::fs::OpenOptions::new()
            .create(true)
            .truncate(true)
            .read(true)
            .write(true)
            .open(&path)
            .unwrap();

        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        let url = url::Url::parse("https://finder.video.qq.com/video?token=t").unwrap();
        let (written, sha) = rt
            .block_on(stream_channels_video_to_file_async(
                &url,
                decode_key,
                Some(plain.len() as u64),
                1024 * 1024,
                &FakeHttp(encoded),
                file,
                |_, _| Ok(()),
            ))
            .expect("streaming MP4 should succeed");
        let _ = std::fs::remove_file(&path);
        assert_eq!(written, plain.len() as u64);
        assert_eq!(sha, expected_sha);
    }
}
