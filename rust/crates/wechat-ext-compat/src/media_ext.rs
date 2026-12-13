//! iOS endpoint restrictions around the upstream media client.

use anyhow::{ensure, Result};
use wechat_protocol::media;
pub use wechat_protocol::media::validate_shared_link_url;
use wechat_protocol::transport::HttpTransport;

/// Both Saved and comment attachments use the same EmojiInfo extensions.
/// A malformed optional group never contributes partial credentials. Keep
/// the URL policy at the call site: only comments admit SNS-only hosts.
pub fn sticker_sources(
    metadata: &wechat_protocol::custom_stickers::CustomStickerMetadata,
) -> wechat_protocol::custom_stickers::StickerSources {
    let mut extra = metadata.sources().unwrap_or_default();
    extra.aes_key = extra
        .aes_key
        .filter(|raw| raw.len() <= 128)
        .map(|raw| raw.trim().to_owned())
        .filter(|key| key.len() == 32 && key.bytes().all(|b| b.is_ascii_hexdigit()));
    if let Some(raw) = extra.extern_md5.take().filter(|raw| !raw.trim().is_empty()) {
        match wechat_protocol::StickerId::parse(raw.trim()) {
            Ok(id) => extra.extern_md5 = Some(id.into()),
            Err(_) => extra.extern_url = None,
        }
    }
    extra
}

/// The upstream list also permits snsvideo.c2c.qq.com.cn, outside the mobile policy.
pub fn validate_ios_sticker_url(value: &str) -> Result<url::Url> {
    let url = media::validate_sticker_url(value)?;
    let host = url.host_str().unwrap_or_default();
    ensure!(
        [
            ".qpic.cn",
            ".tc.qq.com",
            ".tc.qq.com.cn",
            ".wechat.com",
            ".weixin.qq.com",
            ".qlogo.cn"
        ]
        .iter()
        .any(|suffix| host.ends_with(suffix)),
        "sticker_source_not_allowed"
    );
    Ok(url)
}

pub async fn fetch_ios_sticker_original_async(
    url: &str,
    expected_md5: &str,
    http: &dyn HttpTransport,
    progress: impl FnMut(u64, Option<u64>) -> Result<()>,
) -> Result<(Vec<u8>, wechat_media::ImageInspection)> {
    validate_ios_sticker_url(url)?;
    media::fetch_sticker_original_async(url, expected_md5, http, progress).await
}

/// Hosts to pre-resolve for direct iOS sessions. URL acceptance belongs to upstream.
pub const AVATAR_HOSTS: &[&str] = &[
    "wx.qlogo.cn",
    "mmhead.c2c.wechat.com",
    "mmhead.hk.wechat.com",
    "wework.qpic.cn",
];

pub const TP_CHUNK_BYTES: usize = 512 * 1024;
pub const TP_USER_AGENT: &str = "MicroMessenger Client";
const CHANNELS_VIDEO_HOST: &str = "finder.video.qq.com";

pub fn is_public_ip(ip: std::net::IpAddr) -> bool {
    match ip {
        std::net::IpAddr::V4(v4) => {
            !(v4.is_private()
                || v4.is_loopback()
                || v4.is_link_local()
                || v4.is_multicast()
                || v4.is_broadcast()
                || v4.is_documentation()
                || v4.is_unspecified()
                || (v4.octets()[0] == 100 && (64..=127).contains(&v4.octets()[1]))
                || (v4.octets()[0] == 192 && v4.octets()[1] == 0 && v4.octets()[2] == 0)
                || (v4.octets()[0] == 198 && matches!(v4.octets()[1], 18 | 19)))
        }
        std::net::IpAddr::V6(v6) => {
            !(v6.is_loopback()
                || v6.is_unspecified()
                || v6.is_multicast()
                || v6.to_ipv4_mapped().is_some()
                || (v6.segments()[0] & 0xfe00) == 0xfc00
                || (v6.segments()[0] & 0xffc0) == 0xfe80)
        }
    }
}

pub fn validate_pinned_link_thumbnail(
    value: &str,
    address: std::net::SocketAddr,
) -> Result<url::Url> {
    let url = media::validate_link_thumbnail_url(value)?;
    ensure!(
        url.scheme() == "https"
            && address.port() == 443
            && is_public_ip(address.ip())
            && !matches!(address, std::net::SocketAddr::V6(v6) if v6.scope_id() != 0),
        "link_thumbnail_endpoint_not_allowed"
    );
    Ok(url)
}

pub fn validate_avatar_endpoint(url: &url::Url, address: std::net::SocketAddr) -> Result<()> {
    media::validate_avatar_url(url.as_str())?;
    ensure!(
        url.scheme() == "https"
            && address.port() == 443
            && is_public_ip(address.ip())
            && !matches!(address, std::net::SocketAddr::V6(v6) if v6.scope_id() != 0),
        "avatar_endpoint_not_allowed"
    );
    Ok(())
}

pub fn validate_tp_media_endpoint(url: &url::Url, address: std::net::SocketAddr) -> Result<()> {
    ensure!(
        url.scheme() == "https"
            && url.host_str().is_some()
            && url.username().is_empty()
            && url.password().is_none()
            && url.port().is_none()
            && url.fragment().is_none()
            && address.port() == 443
            && is_public_ip(address.ip()),
        "tp_media_source_not_allowed"
    );
    Ok(())
}

pub fn validate_channels_video_endpoint(
    url: &url::Url,
    address: std::net::SocketAddr,
) -> Result<()> {
    ensure!(
        url.scheme() == "https"
            && url.host_str() == Some(CHANNELS_VIDEO_HOST)
            && url.username().is_empty()
            && url.password().is_none()
            && url.port().is_none()
            && url.fragment().is_none()
            && address.port() == 443
            && is_public_ip(address.ip()),
        "channels_video_endpoint_not_allowed"
    );
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn shared_cdn_address_policy_keeps_the_mobile_ipv4_exclusions() {
        for ip in [
            "0.0.0.0",
            "10.0.0.1",
            "127.0.0.1",
            "169.254.1.2",
            "224.0.0.1",
            "255.255.255.255",
            "192.0.2.1",
            "100.64.0.1",
            "100.127.255.255",
            "192.0.0.1",
            "198.18.0.1",
            "198.19.255.255",
        ] {
            assert!(!is_public_ip(ip.parse().unwrap()), "{ip}");
        }
        for ip in ["1.1.1.1", "100.63.255.254", "100.128.0.1", "198.20.0.1"] {
            assert!(is_public_ip(ip.parse().unwrap()), "{ip}");
        }
    }

    #[test]
    fn pinned_images_require_both_upstream_url_and_mobile_address_checks() {
        let public = "1.1.1.1:443".parse().unwrap();
        let private = "127.0.0.1:443".parse().unwrap();
        for host in AVATAR_HOSTS {
            let url = url::Url::parse(&format!("https://{host}/image")).unwrap();
            assert!(validate_avatar_endpoint(&url, public).is_ok());
            assert!(validate_avatar_endpoint(&url, private).is_err());
        }
        for raw in [
            "http://wx.qlogo.cn/a",
            "https://wx.qlogo.cn.example.org/a",
            "https://wx.qlogo.cn/a#frag",
        ] {
            assert!(validate_avatar_endpoint(&url::Url::parse(raw).unwrap(), public).is_err());
        }
        assert!(validate_pinned_link_thumbnail("https://example.org/a", public).is_ok());
        assert!(validate_pinned_link_thumbnail("https://example.org/a", private).is_err());
        assert!(validate_pinned_link_thumbnail("https://127.0.0.1/a", public).is_err());
    }

    #[test]
    fn sticker_policy_keeps_mobile_hosts_without_expanding_scope() {
        for host in [
            "sticker.weixin.qq.com",
            "wx.qlogo.cn",
            "emoji.qpic.cn",
            "wxapp.tc.qq.com.cn",
        ] {
            assert!(validate_ios_sticker_url(&format!("https://{host}/a")).is_ok());
        }
        for url in [
            "https://snsvideo.c2c.qq.com.cn/a",
            "https://qlogo.cn/a",
            "https://a..b.qpic.cn/a",
            "https://wx.qlogo.cn:444/a",
        ] {
            assert!(validate_ios_sticker_url(url).is_err());
        }
    }
}
