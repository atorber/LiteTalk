//! Authenticated web page address upgrade (`geta8key` family).
//!
//! WeChat opens an address in its built-in browser only after the account asks one of five
//! `*geta8key` CGIs to authorize it. The reply carries the address to load, optional request
//! headers and a cookie buffer. Routing follows the WeChat 4.2.1 desktop client.
//! The reply carries credential material, so `Debug` output never includes it.

use anyhow::{ensure, Result};
use base64::{engine::general_purpose::STANDARD, Engine};
use serde::{Deserialize, Serialize};
use std::borrow::Cow;
use std::fmt;
use wechat_ext_rpc::ExtensionRpcSession;
use wechat_protocol::webview_a8key::{self as upstream, select_route, A8KeyRoute};
use wechat_protocol::{protobuf as p, wire, AccountState, MAX_MESSAGE_BYTES};

const MAX_URL_BYTES: usize = 8192;
const MAX_HEADER_BYTES: usize = 8192;
const MAX_COOKIE_BYTES: usize = 16 * 1024;
/// One authorization request.
#[derive(Clone, PartialEq, Eq)]
pub struct WebA8KeyRequest {
    pub url: String,
    pub scene: u32,
    pub reason: u32,
    pub friend_username: Option<String>,
    pub referer: Option<String>,
    pub cookie: Option<Vec<u8>>,
    pub language: String,
    pub request_id: u64,
}

impl WebA8KeyRequest {
    pub fn new(url: impl Into<String>, scene: u32, reason: u32) -> Self {
        Self {
            url: url.into(),
            scene,
            reason,
            friend_username: None,
            referer: None,
            cookie: None,
            language: "zh_CN".to_owned(),
            request_id: 0,
        }
    }
}

impl fmt::Debug for WebA8KeyRequest {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("WebA8KeyRequest(<redacted>)")
    }
}

/// One request header the reply asks the page load to carry.
#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct WebHttpHeader {
    pub name: String,
    pub value: String,
}

/// The reply, ready for the web view.
#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WebA8KeyResponse {
    #[serde(rename = "resolvedURL")]
    pub resolved_url: String,
    #[serde(rename = "shareURL")]
    pub share_url: Option<String>,
    pub title: Option<String>,
    pub content: Option<String>,
    pub username: Option<String>,
    pub a8key: Option<String>,
    pub action_code: u32,
    pub antispam_ticket: Option<String>,
    pub http_headers: Vec<WebHttpHeader>,
    pub cookie_base64: Option<String>,
    pub user_agent: String,
    pub cgi_name: String,
    pub account_username: String,
    pub client_version_hex: String,
    pub authenticated: bool,
}

impl fmt::Debug for WebA8KeyResponse {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("WebA8KeyResponse")
            .field("cgi_name", &self.cgi_name)
            .field("action_code", &self.action_code)
            .field("authenticated", &self.authenticated)
            .field("material", &"<redacted>")
            .finish()
    }
}

fn normalized_language(language: &str) -> &str {
    let ok = !language.is_empty()
        && language.len() <= 16
        && language
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-');
    if ok {
        language
    } else {
        "zh_CN"
    }
}

/// The browser identification string for a platform.
pub fn webview_user_agent(platform: &str, client_version: u32, language: &str) -> String {
    let lang = normalized_language(language);
    match platform {
        "ios" => format!(
            "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 \
             (KHTML, like Gecko) Mobile/15E148 MicroMessenger/8.0.81(0x18005123) \
             NetType/WIFI Language/{lang}"
        ),
        "macos" => format!(
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 \
             (KHTML, like Gecko) MicroMessenger/7.0.20.1781(0x6700143B) \
             MacWechat/3.8.7(0x13080712) UnifiedPCMac Wechat(0x{client_version:08X}) \
             NetType/WIFI Language/{lang}"
        ),
        _ => upstream::webview_user_agent(client_version),
    }
}

fn is_weixin110_block(url: &str) -> bool {
    url::Url::parse(url)
        .ok()
        .and_then(|u| u.host_str().map(|h| h.to_ascii_lowercase()))
        .is_some_and(|host| host == "weixin110.qq.com" || host.ends_with(".weixin110.qq.com") || host == "weixin110.wechat.com")
}

/// Encode the request body after the base request has been built.
pub fn encode_fields(base_request: &[u8], req: &WebA8KeyRequest) -> Result<(A8KeyRoute, Vec<u8>)> {
    let request = upstream::WebA8KeyRequest {
        url: req.url.clone(),
        scene: req.scene,
        reason: req.reason,
        language: req.language.clone(),
    };
    let (route, mut body) =
        upstream::encode_fields(base_request, &request, req.request_id.try_into()?)?;
    if let Some(referer) = &req.referer {
        ensure!(
            referer.len() <= MAX_URL_BYTES && !referer.chars().any(char::is_control),
            "web_url_invalid"
        );
    }
    if let Some(name) = &req.friend_username {
        ensure!(
            !name.is_empty() && name.len() <= 128 && !name.chars().any(char::is_control),
            "web_peer_invalid"
        );
    }
    // Preserve only the extra iOS context. Never override an upstream field.
    if let Some(name) = &req.friend_username {
        body.extend(p::bytes(8, name.as_bytes()));
    }
    if let Some(cookie) = &req.cookie {
        ensure!(cookie.len() <= MAX_COOKIE_BYTES, "web_cookie_invalid");
        if !cookie.is_empty() {
            body.extend(p::bytes(23, &p::buffer(cookie)));
        }
    }
    if let Some(referer) = &req.referer {
        body.extend(p::bytes(24, referer.as_bytes()));
        body.extend(p::bytes(36, referer.as_bytes()));
    }
    Ok((route, body))
}

/// Encode the request body for an account using default or iOS BaseRequest.
pub fn encode_get_a8key_request_with_base(
    state: &AccountState,
    req: &WebA8KeyRequest,
    ios: bool,
) -> Result<(A8KeyRoute, Vec<u8>)> {
    state.validate()?;
    let base = if ios {
        crate::pb_helpers::base_req_ios(state)?
    } else {
        wire::base_request(&state.device, state.uin, 0)?
    };
    let mut req = req.clone();
    // Field 20 is a 32-bit value; the client sends the account's numeric ID.
    req.request_id = if req.request_id == 0 {
        u64::from(state.uin)
    } else {
        u64::from(req.request_id as u32)
    };
    encode_fields(&base, &req)
}

/// Encode the request body for an account.
pub fn encode_get_a8key_request(
    state: &AccountState,
    req: &WebA8KeyRequest,
) -> Result<(A8KeyRoute, Vec<u8>)> {
    encode_get_a8key_request_with_base(state, req, false)
}

fn text(fields: &[p::Field], number: u32, max: usize) -> Result<Option<String>> {
    let Some(raw) = p::optional_data(fields, number)? else {
        return Ok(None);
    };
    if raw.is_empty() {
        return Ok(None);
    }
    ensure!(raw.len() <= max, "web_reply_invalid");
    let value = std::str::from_utf8(raw).map_err(|_| anyhow::anyhow!("web_reply_invalid"))?;
    ensure!(!value.chars().any(|c| c == '\0'), "web_reply_invalid");
    Ok(Some(value.to_owned()))
}

/// Decode a reply. `client_version` and `account_username` describe the account that asked.
pub fn decode_get_a8key_response(
    input: &[u8],
    fallback_url: &str,
    route: A8KeyRoute,
    account_username: &str,
    client_version: u32,
    platform: &str,
    language: &str,
) -> Result<WebA8KeyResponse> {
    ensure!(input.len() <= MAX_MESSAGE_BYTES, "web_reply_invalid");
    let fields = p::decode(input)?;
    let reply = upstream::decode_get_a8key_response(input, route)?;
    let resolved_url = reply.full_url.unwrap_or_else(|| fallback_url.to_owned());
    let a8key = text(&fields, 3, MAX_HEADER_BYTES)?;
    let http_headers: Vec<WebHttpHeader> = reply
        .http_headers
        .into_iter()
        .map(|header| WebHttpHeader {
            name: header.name,
            value: header.value,
        })
        .collect();
    let cookie_base64 = match p::optional_data(&fields, 28)? {
        Some(raw) if !raw.is_empty() => {
            let cookie = p::unbuffer(raw)?;
            ensure!(cookie.len() <= MAX_COOKIE_BYTES, "web_reply_invalid");
            (!cookie.is_empty()).then(|| STANDARD.encode(cookie))
        }
        _ => None,
    };
    let authenticated = !http_headers.is_empty()
        || a8key.as_deref().is_some_and(|k| !k.is_empty())
        || resolved_url != fallback_url;
    Ok(WebA8KeyResponse {
        resolved_url,
        share_url: reply.share_url,
        title: text(&fields, 5, 2048)?,
        content: text(&fields, 6, 8192)?,
        username: text(&fields, 9, 256)?,
        a8key,
        action_code: reply.action_code,
        antispam_ticket: text(&fields, 18, MAX_HEADER_BYTES)?,
        http_headers,
        cookie_base64,
        user_agent: webview_user_agent(platform, client_version, language),
        cgi_name: route
            .path()
            .rsplit('/')
            .next()
            .unwrap_or_default()
            .to_owned(),
        account_username: account_username.to_owned(),
        client_version_hex: format!("{client_version:08X}"),
        authenticated,
    })
}

/// Ask WeChat to authorize an address for this account.
/// On iOS, try the iOS BaseRequest profile first and fall back to desktop (or vice versa)
/// if rejected or redirected to a `weixin110.qq.com` version warning block.
pub async fn resolve_web_a8key_guarded<F>(
    rpc: &ExtensionRpcSession,
    req: &WebA8KeyRequest,
    platform: &str,
    before_submit: F,
) -> Result<WebA8KeyResponse>
where
    F: FnOnce() -> Result<()>,
{
    before_submit()?;
    let route = select_route(&req.url, req.reason)?;
    let input_is_block = is_weixin110_block(&req.url);

    let attempt = |ios: bool| {
        let req_c = req.clone();
        let fallback_c = req.url.clone();
        let platform_c = platform.to_owned();
        let lang_c = req.language.clone();
        async move {
            let client_ver = if ios {
                Some(crate::pb_helpers::IOS_CLIENT_VERSION)
            } else {
                None
            };
            rpc.call_cgi_guarded_with_client_version(
                client_ver,
                move |state| {
                    let (r, body) = encode_get_a8key_request_with_base(state, &req_c, ios)?;
                    Ok((r.cgi_id(), Cow::Borrowed(r.path()), body))
                },
                move |state, reply| {
                    let eff_ver = if ios {
                        crate::pb_helpers::IOS_CLIENT_VERSION
                    } else {
                        state.device.client_version as u32
                    };
                    decode_get_a8key_response(
                        reply,
                        &fallback_c,
                        route,
                        &state.own_username,
                        eff_ver,
                        &platform_c,
                        &lang_c,
                    )
                },
                || Ok(()),
            )
            .await
        }
    };

    let primary_ios = platform.eq_ignore_ascii_case("ios");
    let first = attempt(primary_ios).await;
    let should_retry = match &first {
        Ok(resp) => !input_is_block && is_weixin110_block(&resp.resolved_url),
        Err(err) => !wechat_ext_rpc::is_session_rejected_any(err),
    };

    let mut chosen = if should_retry {
        match attempt(!primary_ios).await {
            Ok(second) => Ok(second),
            Err(second_err) => {
                if first.is_ok() {
                    first
                } else {
                    Err(second_err)
                }
            }
        }
    } else {
        first
    };

    if let Ok(ref mut resp) = chosen {
        if !input_is_block && is_weixin110_block(&resp.resolved_url) {
            resp.resolved_url = req.url.clone();
            resp.authenticated = false;
        }
    }
    chosen
}

#[cfg(test)]
mod tests {
    use super::*;

    fn reply(parts: &[Vec<u8>]) -> Vec<u8> {
        let base = p::message(&[p::uint(1, 0)]).unwrap();
        let mut all = vec![p::bytes(1, &base)];
        all.extend_from_slice(parts);
        p::message(&all).unwrap()
    }

    #[test]
    fn routes_follow_the_desktop_client() {
        let r = |u: &str, op| select_route(u, op).unwrap();
        assert_eq!(r("https://mp.weixin.qq.com/s/abc", 2), A8KeyRoute::Mp);
        assert_eq!(r("https://open.weixin.qq.com/x", 2), A8KeyRoute::Mp);
        assert_eq!(r("https://pay.example.com/#wechat_pay", 2), A8KeyRoute::Pay);
        assert_eq!(r("https://news.qq.com/a", 2), A8KeyRoute::WeChat);
        assert_eq!(r("https://qq.com/", 2), A8KeyRoute::WeChat);
        assert_eq!(r("https://example.com/", 2), A8KeyRoute::ThirdParty);
        assert_eq!(r("https://example.com/", 5), A8KeyRoute::Minor);
        assert_eq!(
            [812, 238, 835, 233, 226],
            [
                A8KeyRoute::Minor,
                A8KeyRoute::Mp,
                A8KeyRoute::Pay,
                A8KeyRoute::WeChat,
                A8KeyRoute::ThirdParty
            ]
            .map(A8KeyRoute::cgi_id)
        );
        assert_eq!(
            A8KeyRoute::ThirdParty.path(),
            "/cgi-bin/micromsg-bin/3rd-geta8key"
        );
    }

    #[test]
    fn invalid_addresses_are_rejected() {
        for bad in [
            "",
            "javascript:alert(1)",
            "file:///etc/hosts",
            "ftp://a.invalid/",
            "https://",
            "https://a.invalid/\nx",
        ] {
            assert!(select_route(bad, 2).is_err(), "{bad}");
        }
        assert!(select_route(&format!("https://a.invalid/{}", "x".repeat(9000)), 2).is_err());
    }

    #[test]
    fn request_carries_the_verified_fields() {
        let mut req = WebA8KeyRequest::new("https://mp.weixin.qq.com/s/abc", 2, 1);
        req.friend_username = Some("1234@chatroom".into());
        req.referer = Some("https://mp.weixin.qq.com/".into());
        req.cookie = Some(vec![1, 2, 3]);
        req.request_id = 77;
        let base = p::message(&[p::uint(2, 9)]).unwrap();
        let (route, body) = encode_fields(&base, &req).unwrap();
        assert_eq!(route, A8KeyRoute::Mp);
        let f = p::decode(&body).unwrap();
        assert_eq!(p::scalar(&f, 2).unwrap(), 2);
        let url = p::decode(p::data(&f, 7).unwrap()).unwrap();
        assert_eq!(p::data(&url, 1).unwrap(), b"https://mp.weixin.qq.com/s/abc");
        assert_eq!(p::data(&f, 8).unwrap(), b"1234@chatroom");
        assert_eq!(p::scalar(&f, 10).unwrap(), 2);
        assert_eq!(p::scalar(&f, 14).unwrap(), 1);
        assert_eq!(p::scalar(&f, 16).unwrap(), 0);
        let base_req = upstream::WebA8KeyRequest {
            url: req.url.clone(),
            scene: 2,
            reason: 1,
            language: req.language.clone(),
        };
        assert!(body.starts_with(&upstream::encode_fields(&base, &base_req, 77).unwrap().1));
        assert_eq!(p::scalar(&f, 20).unwrap(), 77);
        assert_eq!(
            p::unbuffer(p::data(&f, 23).unwrap()).unwrap(),
            vec![1, 2, 3]
        );
        assert_eq!(p::data(&f, 24).unwrap(), b"https://mp.weixin.qq.com/");
        assert_eq!(p::data(&f, 36).unwrap(), b"https://mp.weixin.qq.com/");
        assert!(p::optional(&f, 26).unwrap().is_none());
        assert_eq!(p::data(&f, 39).unwrap(), b"zh_CN");
        assert!(p::optional(&f, 11).unwrap().is_none());
    }

    #[test]
    fn response_is_decoded_with_headers_and_cookie() {
        let header = |k: &str, v: &str| {
            p::bytes(
                25,
                &p::message(&[p::bytes(1, k.as_bytes()), p::bytes(2, v.as_bytes())]).unwrap(),
            )
        };
        let input = reply(&[
            p::bytes(2, b"https://mp.weixin.qq.com/s/abc?pass_ticket=x"),
            p::bytes(3, b"key"),
            p::uint(4, 7),
            p::bytes(5, "标题".as_bytes()),
            header("x-wechat-uin", "123"),
            header("x-wechat-key", "abc"),
            p::bytes(28, &p::buffer(&[9, 8])),
        ]);
        let out = decode_get_a8key_response(
            &input,
            "https://mp.weixin.qq.com/s/abc",
            A8KeyRoute::Mp,
            "wxid_test",
            0x28000000,
            "ios",
            "zh_CN",
        )
        .unwrap();
        assert_eq!(
            out.resolved_url,
            "https://mp.weixin.qq.com/s/abc?pass_ticket=x"
        );
        assert_eq!(out.action_code, 7);
        assert_eq!(out.title.as_deref(), Some("标题"));
        assert_eq!(out.http_headers.len(), 2);
        assert_eq!(out.http_headers[0].name, "x-wechat-uin");
        assert_eq!(out.cookie_base64.as_deref(), Some("CQg="));
        assert!(out.authenticated);
        assert_eq!(out.cgi_name, "mp-geta8key");
        assert!(!format!("{out:?}").contains("pass_ticket"));
    }

    #[test]
    fn http_wechat_pages_are_upgraded_to_https() {
        let input = reply(&[p::bytes(2, b"http://mp.weixin.qq.com/s/abc?pass_ticket=x")]);
        let out = decode_get_a8key_response(
            &input,
            "https://mp.weixin.qq.com/s/abc",
            A8KeyRoute::Mp,
            "u",
            1,
            "ios",
            "zh_CN",
        )
        .unwrap();
        assert_eq!(
            out.resolved_url,
            "https://mp.weixin.qq.com/s/abc?pass_ticket=x"
        );
        assert_eq!(
            decode_get_a8key_response(
                &reply(&[p::bytes(2, b"http://example.com/a")]),
                "https://example.com",
                A8KeyRoute::ThirdParty,
                "u",
                1,
                "ios",
                "zh_CN"
            )
            .unwrap()
            .resolved_url,
            "http://example.com/a"
        );
    }

    #[test]
    fn empty_reply_falls_back_and_is_not_authenticated() {
        let out = decode_get_a8key_response(
            &reply(&[]),
            "https://example.com/",
            A8KeyRoute::ThirdParty,
            "wxid_test",
            1,
            "linux",
            "",
        )
        .unwrap();
        assert_eq!(out.resolved_url, "https://example.com/");
        assert!(!out.authenticated);
    }

    #[test]
    fn rejection_and_bad_replies_fail() {
        let base = p::message(&[p::uint(1, (-3i32) as u32 as u64)]).unwrap();
        let rejected = p::message(&[p::bytes(1, &base)]).unwrap();
        let err = decode_get_a8key_response(
            &rejected,
            "https://a.invalid/",
            A8KeyRoute::WeChat,
            "u",
            1,
            "ios",
            "zh_CN",
        )
        .unwrap_err();
        assert_eq!(
            wechat_protocol::ServiceRejected::find(&err).map(|r| r.code),
            Some(-3)
        );
        let bad_url = reply(&[p::bytes(2, b"javascript:alert(1)")]);
        assert!(decode_get_a8key_response(
            &bad_url,
            "https://a.invalid/",
            A8KeyRoute::WeChat,
            "u",
            1,
            "ios",
            "zh_CN"
        )
        .is_err());
        let bad_header = reply(&[p::bytes(
            25,
            &p::message(&[p::bytes(1, b"x"), p::bytes(2, b"a\r\nb")]).unwrap(),
        )]);
        assert!(decode_get_a8key_response(
            &bad_header,
            "https://a.invalid/",
            A8KeyRoute::WeChat,
            "u",
            1,
            "ios",
            "zh_CN"
        )
        .is_err());
    }

    #[test]
    fn user_agents_name_the_platform() {
        let ios = webview_user_agent("ios", 0x18005123, "zh_CN");
        assert!(ios.contains("iPhone"));
        assert!(ios.contains("MicroMessenger/8.0.81(0x18005123)"));
        assert!(!ios.contains("UnifiedPCMac"));
        assert!(!ios.contains("MacWechat"));
        assert!(!ios.contains("7.0.20"));
        assert!(is_weixin110_block("https://weixin110.qq.com/cgi-bin/mmspamsupport-bin/newredirectconfirmcgi?main_type=1"));
        assert!(!is_weixin110_block("https://mp.weixin.qq.com/s/abc"));
        let mac = webview_user_agent("macos", 0x2800_0000, "en_US");
        assert!(mac.contains("UnifiedPCMac Wechat(0x28000000)") && mac.ends_with("Language/en_US"));
        let linux = webview_user_agent("linux", 255, "bad lang!");
        assert!(linux.contains("X11") && linux.contains("Wechat(0xff)"));
        assert_eq!(linux, upstream::webview_user_agent(255));
    }
}
