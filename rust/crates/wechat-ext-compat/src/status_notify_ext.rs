//! Upstream owns the account, peer, XML shape, opcode and cutoff checks.
//! Only normalize the two mobile spellings inside a single lastMessage argument.
use serde::{Deserialize, Serialize};
pub use upstream::RemoteThreadRead;
use wechat_protocol::{read_control as upstream, wire::AddMessage};

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct LastMessage {
    #[serde(rename = "messageSvrId", alias = "serverId")]
    server_id: String,
    #[serde(rename = "MsgCreateTime", alias = "createTime")]
    create_time: String,
}

fn mobile_aliases(message: &AddMessage) -> Option<AddMessage> {
    if message.message_type != 51 || message.content.len() > 1024 * 1024 {
        return None;
    }
    let xml = std::str::from_utf8(&message.content).ok()?;
    if !xml.contains("\"serverId\"") && !xml.contains("\"createTime\"") {
        return None;
    }
    let doc = roxmltree::Document::parse_with_options(
        xml,
        roxmltree::ParsingOptions {
            nodes_limit: 4096,
            allow_dtd: false,
            ..Default::default()
        },
    )
    .ok()?;
    let mut args = doc.descendants().filter(|n| n.has_tag_name("arg"));
    let arg = args.next()?;
    if args.next().is_some()
        || arg.attributes().len() != 0
        || arg.namespaces().len() != 0
        || arg.children().count() != 1
        || !arg.first_child()?.is_text()
    {
        return None;
    }
    let last: LastMessage = serde_json::from_str(arg.text()?).ok()?;
    // Never interpolate arbitrary JSON into the XML envelope.
    if !last
        .server_id
        .bytes()
        .chain(last.create_time.bytes())
        .all(|v| v.is_ascii_digit())
    {
        return None;
    }
    let mut normalized = xml.to_owned();
    normalized.replace_range(
        arg.range(),
        &format!("<arg>{}</arg>", serde_json::to_string(&last).ok()?),
    );
    let mut copy = message.clone();
    copy.content = normalized.into_bytes();
    Some(copy)
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum ReadKind {
    Read,
    Entry,
    Exit,
}

pub fn remote_read(message: &AddMessage, own: &str) -> Option<(RemoteThreadRead, ReadKind)> {
    let parse = |msg: &AddMessage| {
        upstream::parse_remote_thread_read(msg, own)
            .map(|r| (r, ReadKind::Read))
            .or_else(|| {
                upstream::parse_remote_thread_entry_read(msg, own).map(|r| (r, ReadKind::Entry))
            })
            .or_else(|| {
                upstream::parse_remote_thread_exit_read(msg, own).map(|r| (r, ReadKind::Exit))
            })
    };
    parse(message).or_else(|| parse(&mobile_aliases(message)?))
}
