//! Additional Mini Program and search routes absent from the upstream client.
//! Payments, including red packets, go through the upstream route checks.

use anyhow::{ensure, Result};
use std::time::Duration;
use wechat_protocol::crypto::{expand, hmac, random, sha256};
use wechat_protocol::mmtls::{
    frame, open, seal, section, validate_host, Cursor, Record, ShortSession, VERSION,
};
use wechat_protocol::transport::{Clock, HttpMethod, HttpRequest, HttpTransport};
use wechat_protocol::MAX_MESSAGE_BYTES;

const MAX_RECORD_PLAINTEXT: usize = u16::MAX as usize - 16;
const ALLOWED_PREFIXES: [&str; 6] = [
    "/cgi-bin/mmbiz-bin/",
    "/cgi-bin/mmsearch-bin/",
    "/cgi-bin/mmlistenappsvr/",
    "/cgi-bin/spr-bin/",
    "/cgi-bin/mmoc-bin/hardware/",
    "/cgi-bin/mmbizlistenappsvr/",
];

pub(crate) fn is_extended_route(path: &str) -> bool {
    path == "/cgi-bin/micromsg-bin/getconnectinfo"
        || path == "/cgi-bin/micromsg-bin/bakchatcreateqrcode"
        || path == "/cgi-bin/micromsg-bin/statusnotify"
        || path == "/cgi-bin/micromsg-bin/mmsnssearchobject"
        || path == "/cgi-bin/micromsg-bin/findertopstoryflow"
        || path == "/cgi-bin/mmpay-bin/newaaquerydetail"
        || ALLOWED_PREFIXES.iter().any(|p| path.starts_with(p))
}

pub(crate) fn validate_extended_route(path: &str) -> Result<()> {
    ensure!(is_extended_route(path), "Unsupported native route");
    ensure!(
        !path.contains("..")
            && path
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'/' | b'-' | b'_')),
        "Unsupported native route"
    );
    Ok(())
}

fn sized(b: &[u8]) -> Result<Vec<u8>> {
    ensure!(b.len() <= u16::MAX as usize, "Section too large");
    Ok([(b.len() as u16).to_be_bytes().as_slice(), b].concat())
}

fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    use subtle::ConstantTimeEq;
    a.len() == b.len() && bool::from(a.ct_eq(b))
}

fn early_hello(session: &ShortSession, now: u32) -> Result<(Vec<u8>, Vec<u8>)> {
    let ticket = &session.ticket;
    ensure!(
        ticket.nonce.len() == 12 && !ticket.opaque.is_empty(),
        "Invalid short ticket"
    );
    let encoded = [
        vec![ticket.kind],
        ticket.lifetime.to_be_bytes().to_vec(),
        sized(&[])?,
        ticket.reserved.to_be_bytes().to_vec(),
        sized(&ticket.nonce)?,
        sized(&ticket.opaque)?,
    ]
    .concat();
    let ext = section(&[0x0fu16.to_be_bytes().to_vec(), vec![1], section(&encoded)].concat());
    let hello = section(
        &[
            vec![1],
            VERSION.to_le_bytes().to_vec(),
            vec![1],
            0xa8u16.to_be_bytes().to_vec(),
            random::<32>()?.to_vec(),
            now.to_be_bytes().to_vec(),
            section(&[vec![1], ext].concat()),
        ]
        .concat(),
    );
    let extensions = section(
        &[
            vec![8],
            section(
                &[
                    vec![1],
                    section(&[0x12u16.to_be_bytes().to_vec(), now.to_be_bytes().to_vec()].concat()),
                ]
                .concat(),
            ),
        ]
        .concat(),
    );
    Ok((hello, extensions))
}

fn prepare(
    session: &ShortSession,
    host: &str,
    path: &str,
    payload: &[u8],
    now: u32,
) -> Result<(Vec<u8>, Vec<u8>, Vec<u8>)> {
    validate_host(host)?;
    validate_extended_route(path)?;
    ensure!(payload.len() <= MAX_MESSAGE_BYTES, "Payload too large");
    let (hello, extensions) = early_hello(session, now)?;
    let keys = expand(
        &session.access_psk,
        &[b"early data key expansion".as_slice(), &sha256(&hello)].concat(),
        28,
    )?;
    let route = section(
        &[
            sized(path.as_bytes())?,
            sized(host.as_bytes())?,
            section(payload),
        ]
        .concat(),
    );
    let mut wire = [
        frame(0x19, &hello)?,
        seal(0x19, &extensions, &keys[..16], &keys[16..], 1)?,
    ]
    .concat();
    let mut sequence = 2;
    for chunk in route.chunks(MAX_RECORD_PLAINTEXT) {
        wire.extend(seal(0x17, chunk, &keys[..16], &keys[16..], sequence)?);
        sequence += 1;
    }
    wire.extend(seal(
        0x15,
        &section(&[0, 1, 1]),
        &keys[..16],
        &keys[16..],
        sequence,
    )?);
    Ok((hello, extensions, wire))
}

fn decode_reply(
    input: &[u8],
    session: &ShortSession,
    hello: &[u8],
    extensions: &[u8],
) -> Result<Vec<u8>> {
    let mut c = Cursor::new(input);
    let mut records = vec![];
    let mut consumed = 0usize;
    while consumed < input.len() {
        let h: [u8; 5] = c.take(5)?.try_into()?;
        ensure!(
            (0x15..=0x19).contains(&h[0]) && u16::from_be_bytes([h[1], h[2]]) == VERSION,
            "Invalid shortlink header"
        );
        let len = u16::from_be_bytes([h[3], h[4]]) as usize;
        records.push(Record {
            header: h,
            body: c.take(len)?.to_vec(),
        });
        consumed += 5 + len;
    }
    ensure!(
        records.len() >= 4
            && records[0].header[0] == 0x16
            && records[1].header[0] == 0x16
            && records.last().unwrap().header[0] == 0x15
            && records[2..records.len() - 1]
                .iter()
                .all(|r| r.header[0] == 0x17),
        "Invalid shortlink sequence"
    );
    let server = &records[0];
    let mut top = Cursor::new(&server.body);
    let mut b = Cursor::new(top.sized(4)?);
    top.end()?;
    ensure!(
        b.uint(1)? == 2 && b.take(2)? == VERSION.to_le_bytes() && b.uint(2)? == 0xa8,
        "Unsupported shortlink selection"
    );
    b.take(32)?;
    let mut e = Cursor::new(b.sized(4)?);
    b.end()?;
    ensure!(e.uint(1)? == 0, "Unsupported shortlink extensions");
    e.end()?;
    let transcript = [hello, extensions, &server.body].concat();
    let keys = expand(
        &session.access_psk,
        &[b"handshake key expansion".as_slice(), &sha256(&transcript)].concat(),
        28,
    )?;
    let finish_plain = open(&records[1], &keys[..16], &keys[16..], 1)?;
    let mut ft = Cursor::new(&finish_plain);
    let mut fb = Cursor::new(ft.sized(4)?);
    ft.end()?;
    ensure!(fb.uint(1)? == 0x14, "Unexpected handshake message");
    let finish = fb.sized(2)?.to_vec();
    fb.end()?;
    let expected = hmac(
        &expand(&session.access_psk, b"server finished", 32)?,
        &sha256(&transcript),
    )?;
    ensure!(
        constant_time_eq(&finish, &expected),
        "Shortlink Finished failed"
    );
    let mut plain = vec![];
    for (i, r) in records[2..records.len() - 1].iter().enumerate() {
        plain.extend(open(r, &keys[..16], &keys[16..], i as u64 + 2)?);
        ensure!(
            plain.len() <= MAX_MESSAGE_BYTES,
            "Shortlink plaintext too large"
        );
    }
    ensure!(
        open(
            records.last().unwrap(),
            &keys[..16],
            &keys[16..],
            records.len() as u64 - 1
        )? == section(&[0, 1, 1]),
        "Unexpected shortlink close"
    );
    Ok(plain)
}

pub(crate) async fn short_exchange_ext_async(
    session: &ShortSession,
    host: &str,
    path: &str,
    payload: &[u8],
    timeout: Duration,
    http: &dyn HttpTransport,
    clock: &dyn Clock,
) -> Result<Vec<u8>> {
    let (hello, extensions, wire) = prepare(session, host, path, payload, clock.unix_time_secs()?)?;
    let url = url::Url::parse(&format!(
        "http://{host}/mmtls/{}",
        hex::encode(random::<4>()?)
    ))?;
    let response = http
        .send(HttpRequest {
            method: HttpMethod::Post,
            url,
            headers: vec![
                ("Content-Type".into(), "application/octet-stream".into()),
                ("User-Agent".into(), "MicroMessenger Client".into()),
                ("Upgrade".into(), "mmtls".into()),
                ("Accept".into(), "*/*".into()),
                ("Cache-Control".into(), "no-cache".into()),
                ("Connection".into(), "close".into()),
            ],
            body: wire,
            timeout,
            max_response_bytes: MAX_MESSAGE_BYTES,
        })
        .await?;
    ensure!(
        response.status == 200,
        "Native shortlink HTTP status {}",
        response.status
    );
    ensure!(
        response.body.len() <= MAX_MESSAGE_BYTES,
        "Shortlink receive budget exceeded"
    );
    decode_reply(&response.body, session, &hello, &extensions)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn extended_routes_are_strict() {
        for ok in [
            "/cgi-bin/mmbiz-bin/wxaattr/wxaattrsync",
            "/cgi-bin/mmbiz-bin/wxaapp/batchgetwxadownloadurl",
            "/cgi-bin/mmbiz-bin/wxaapp_getauthinfo",
            "/cgi-bin/mmsearch-bin/searchsuggestion",
            "/cgi-bin/mmlistenappsvr/discover",
            "/cgi-bin/spr-bin/webtranslationh5",
            "/cgi-bin/mmoc-bin/hardware/getsteplist",
            "/cgi-bin/mmoc-bin/hardware/uploaddevicestep",
            "/cgi-bin/mmoc-bin/hardware/getwerunfollowerlist",
            "/cgi-bin/mmbizlistenappsvr/bizlistenaudioinit",
            "/cgi-bin/mmbizlistenappsvr/bizlistengetasrparagraph",
            "/cgi-bin/micromsg-bin/mmsnssearchobject",
            "/cgi-bin/micromsg-bin/findertopstoryflow",
            "/cgi-bin/mmsearch-bin/mmwebrecommend",
            "/cgi-bin/mmsearch-bin/searchrecommendflow",
            "/cgi-bin/mmbiz-bin/timeline/getrecommendfeedsv2",
            "/cgi-bin/mmsearch-bin/usercloserecommend",
            "/cgi-bin/mmsearch-bin/colikepost",
            "/cgi-bin/mmsearch-bin/topstorypluginpostcomment",
            "/cgi-bin/mmsearch-bin/topstorypluginsetcomment",
            "/cgi-bin/mmlistenappsvr/listensearchsug",
            "/cgi-bin/mmlistenappsvr/listencommentinfo",
            "/cgi-bin/mmlistenappsvr/listenaudiomodifyfeedlist",
        ] {
            assert!(validate_extended_route(ok).is_ok(), "{ok}");
        }
        for bad in [
            "/cgi-bin/mmpay-bin/receivewxhb",
            "/cgi-bin/mmpay-bin/openwxhb",
            "/cgi-bin/mmpay-bin/qrydetailwxhb",
            "/cgi-bin/mmpay-bin/other",
            "/cgi-bin/mmbiz-bin/../micromsg-bin/x",
            "/cgi-bin/mmbiz-bin/a?b=1",
            "/cgi-bin/other-bin/x",
            "/cgi-bin/mmbiz-bin/a b",
            "http://evil/cgi-bin/mmbiz-bin/x",
        ] {
            assert!(validate_extended_route(bad).is_err(), "{bad}");
        }
        assert!(validate_host("short.weixin.qq.com").is_ok());
        assert!(validate_host("a/b").is_err());
        assert!(validate_host("").is_err());
        assert!(validate_host("bad..example").is_err());
        assert!(validate_host("-bad.example").is_err());
    }

    #[test]
    fn constant_time_eq_matches_equality() {
        assert!(constant_time_eq(b"abc", b"abc"));
        assert!(!constant_time_eq(b"abc", b"abd"));
        assert!(!constant_time_eq(b"abc", b"ab"));
    }
}
