//! Display-only rendering of appmsg subtype 19 (Combine and Forward).
//! Upstream parses the transcript. iOS additionally projects rich items and scoped media locators.
use crate::xml_read::optional_child as strict_child;
use roxmltree::{Document, Node, ParsingOptions};
use serde::Serialize;
use wechat_protocol::chat_history::{
    self, ChatHistory, ChatHistoryItem, ChatHistoryUnavailable, MAX_DEPTH, MAX_XML_BYTES,
    MAX_XML_NODES,
};
const MAX_PARSED_BYTES: usize = 2 * MAX_XML_BYTES;
const MAX_OUTPUT_BYTES: usize = 64 * 1024;
const TRUNCATED: &str = "\n[Chat History truncated]";
const UNAVAILABLE: &str = "[Chat History unavailable]";

fn parse(xml: &str) -> Option<Document<'_>> {
    if xml.len() > MAX_XML_BYTES {
        return None;
    }
    Document::parse_with_options(
        xml,
        ParsingOptions {
            allow_dtd: false,
            nodes_limit: MAX_XML_NODES,
            ..Default::default()
        },
    )
    .ok()
}

fn child<'a, 'input>(node: Node<'a, 'input>, name: &str) -> Option<Node<'a, 'input>> {
    node.children()
        .find(|node| node.has_tag_name(name) && node.tag_name().namespace().is_none())
}

/// Only direct text, including CDATA. XML entities have already been decoded
/// by roxmltree at this layer; do not unescape this string a second time.
fn text(node: Node<'_, '_>) -> Option<String> {
    let value: String = node
        .children()
        .filter(|node| node.is_text())
        .filter_map(|node| node.text())
        .collect();
    let value = value.trim();
    (!value.is_empty()).then(|| value.to_owned())
}

fn field(node: Node<'_, '_>, name: &str) -> Option<String> {
    text(child(node, name)?)
}

fn utf8_prefix(value: &str, max_bytes: usize) -> &str {
    let mut end = max_bytes.min(value.len());
    while !value.is_char_boundary(end) {
        end -= 1;
    }
    &value[..end]
}

/// Keep the legacy title-only fallback, but never return unbounded XML.
fn fallback_title(title: &str) -> String {
    if title.is_empty() {
        return "[Chat History unavailable]".into();
    }
    if title.len() <= MAX_OUTPUT_BYTES {
        return title.to_owned();
    }
    format!(
        "{}{TRUNCATED}",
        utf8_prefix(title, MAX_OUTPUT_BYTES - TRUNCATED.len())
    )
}

#[derive(Default)]
struct Renderer {
    output: String,
    truncated: bool,
}

impl Renderer {
    fn line(&mut self, depth: usize, value: &str) {
        if self.truncated {
            return;
        }
        let line = format!(
            "{}{}{value}",
            if self.output.is_empty() { "" } else { "\n" },
            "  ".repeat(depth)
        );
        let available = (MAX_OUTPUT_BYTES - TRUNCATED.len()).saturating_sub(self.output.len());
        if line.len() > available {
            self.output.push_str(utf8_prefix(&line, available));
            self.truncate();
        } else {
            self.output.push_str(&line);
        }
    }

    fn truncate(&mut self) {
        if !self.truncated {
            self.output.push_str(TRUNCATED);
            self.truncated = true;
        }
    }

    fn entries(&mut self, items: &[ChatHistoryItem], depth: usize) {
        for item in items {
            if self.truncated {
                break;
            }
            let mut line = String::new();
            if let Some(sender) = &item.sender_name {
                line.push_str(sender);
                line.push_str(": ");
            }
            if item.items.is_some() || item.unavailable.is_some() {
                line.push_str("[Chat History] ");
            }
            line.push_str(
                item.title
                    .as_deref()
                    .or(item.text.as_deref())
                    .unwrap_or("[media]"),
            );
            self.line(depth, &line);
            if let Some(nested) = &item.items {
                self.entries(nested, depth + 1);
            } else if let Some(reason) = item.unavailable {
                self.line(
                    depth + 1,
                    match reason {
                        ChatHistoryUnavailable::DepthLimit => {
                            "[Nested chat history omitted: depth limit]"
                        }
                        _ => "[Nested chat history unavailable]",
                    },
                );
            }
        }
    }

    fn history(&mut self, history: &ChatHistory) {
        self.entries(&history.items, 0);
        if history.truncated {
            self.truncate();
        }
    }
}

fn render_history(content: &str, subtype: i32) -> Option<String> {
    let card = chat_history::read(content)?;
    if card.subtype != subtype {
        return None;
    }
    let Some(history) = card.history else {
        return Some(if subtype == 40 {
            unavailable_stub_body(&card.title, card.description.as_deref())
        } else {
            fallback_title(&card.title)
        });
    };
    let mut renderer = Renderer::default();
    renderer.line(0, format!("[Chat History] {}", card.title).trim_end());
    renderer.history(&history);
    Some(renderer.output)
}

pub fn render(content: &str) -> Option<String> {
    render_history(content, 19)
}

fn unavailable_stub_body(title: &str, description: Option<&str>) -> String {
    let title = title.trim();
    let description = description
        .map(str::trim)
        .filter(|value| !value.is_empty() && *value != title);
    if title.is_empty() && description.is_none() {
        return UNAVAILABLE.into();
    }
    let mut prefix = if title.is_empty() {
        "[Chat History]".to_owned()
    } else {
        format!("[Chat History] {title}")
    };
    if let Some(des) = description {
        prefix.push('\n');
        prefix.push_str(des);
    }
    let trailer = format!("\n{UNAVAILABLE}");
    let budget = MAX_OUTPUT_BYTES.saturating_sub(trailer.len());
    if prefix.len() > budget {
        prefix = utf8_prefix(&prefix, budget).to_owned();
    }
    format!("{prefix}{trailer}")
}

/// Render an unexpanded subtype-40 ("BigXml") forwarded chat-history stub.
///
/// Only handles subtype-40 messages whose `<realinnertype>` is `19` (or that
/// carry an inline `<recorditem>` without a conflicting `<realinnertype>`).
/// When an inline `<recorditem>` is present and valid, its entries are rendered
/// identically to subtype 19; otherwise an explicit unavailable marker is
/// returned so callers can distinguish an unexpanded card from empty content.
pub fn render_big_xml(content: &str) -> Option<String> {
    render_history(content, 40)
}

/// Maximum expanded payload supported by the direct attachment protocol.
pub const MAX_FORWARDED_XML_BYTES: usize = MAX_XML_BYTES;

/// Structured item decoded from `<recordinfo><datalist><dataitem>` for rich UI rendering.
#[derive(Clone, Debug, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ForwardedItem {
    pub path: String,
    pub depth: u8,
    pub data_type: u32,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub sender_name: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub sender_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub sender_avatar_url: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub timestamp_text: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub timestamp_epoch: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub title: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub desc: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub file_ext: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub file_size: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub link_url: Option<String>,
    pub has_media: bool,
    pub has_thumb: bool,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub nested_items: Vec<ForwardedItem>,
}

/// Rust-internal media locator for one `<dataitem>` inside an authenticated forwarded message.
#[derive(Clone, Debug)]
pub struct ForwardedMediaLocator {
    pub data_type: u32,
    pub file_id: Option<String>,
    pub aes_key: Option<String>,
    pub tp_url: Option<String>,
    pub tp_auth_key: Option<String>,
    pub expected_bytes: Option<u64>,
    pub file_ext: Option<String>,
    pub title: Option<String>,
    pub is_thumb: bool,
}

/// Metadata from a recognized forwarding record. No nested attachment locator
/// or link is emitted for display.
pub struct ForwardedPreview {
    /// Title of the forwarded bundle.
    pub title: Option<String>,
    /// Sender-supplied summary, kept distinct from decoded record entries.
    pub summary: Option<String>,
    /// Entries rendered as plain text in original order.
    pub transcript: Option<String>,
    /// Structured items with sender, timestamp, and media availability flags.
    pub items: Vec<ForwardedItem>,
    /// Whether entries were clipped to the portable renderer's resource limits.
    pub truncated: bool,
    /// Present only on an unambiguous subtype-40 stub with subtype-19 content.
    pub download: Option<ForwardedStub>,
}

/// Locator fields only; the authenticated message supplies peer and server ID.
pub struct ForwardedStub {
    /// App ID, empty when omitted by the stub.
    pub app_id: String,
    /// SDK version, zero when omitted by the stub.
    pub sdk_version: u32,
    /// Attachment ID, empty when omitted by the stub.
    pub media_id: String,
    /// Nonzero length hint when the stub provides it.
    pub total_length: u32,
}

fn strict_field(parent: Node<'_, '_>, name: &str) -> Option<Option<String>> {
    let Some(node) = strict_child(parent, name)? else {
        return Some(None);
    };
    if node.children().any(|n| n.is_element()) {
        return None;
    }
    Some(text(node))
}

fn strict_stub(app: Node<'_, '_>) -> Option<ForwardedStub> {
    let safe = |value: &str, max| value.len() <= max && !value.chars().any(char::is_control);
    let app_id = app.attribute("appid").unwrap_or_default();
    if !safe(app_id, 512) || strict_field(app, "realinnertype")?? != "19" {
        return None;
    }
    let sdk_version = match app.attribute("sdkver") {
        Some(value) => value.trim().parse::<u32>().ok()?,
        None => 0,
    };
    let attach = strict_child(app, "appattach")?;
    let (media_id, total_length) = match attach {
        Some(node) => {
            let media_id = strict_field(node, "attachid")?.unwrap_or_default();
            if !safe(&media_id, 2048) {
                return None;
            }
            let len = match strict_field(node, "totallen")? {
                Some(value) => value.parse::<u32>().ok()?,
                None => 0,
            };
            if len as usize > MAX_XML_BYTES {
                return None;
            }
            (media_id, len)
        }
        None => (String::new(), 0),
    };
    Some(ForwardedStub {
        app_id: app_id.into(),
        sdk_version,
        media_id,
        total_length,
    })
}

fn bounded_metadata(app: Node<'_, '_>, name: &str) -> Option<String> {
    let value = strict_field(app, name)??;
    Some(utf8_prefix(&value, 4096).to_owned())
}

fn inspect(content: &str, direct_only: bool) -> Option<ForwardedPreview> {
    let document = parse(content)?;
    if document
        .descendants()
        .any(|n| n.ancestors().take(34).count() > 32)
    {
        return None;
    }
    let root = document.root_element();
    if root.tag_name().namespace().is_some() {
        return None;
    }
    let app = match root.tag_name().name() {
        "msg" => strict_child(root, "appmsg")??,
        "appmsg" => root,
        _ => return None,
    };
    let subtype = strict_field(app, "type")??.parse::<u32>().ok()?;
    let record = strict_child(app, "recorditem")?;
    let mut download = None;
    match subtype {
        19 => {}
        40 if !direct_only => match strict_field(app, "realinnertype")?.as_deref() {
            Some("19") => download = strict_stub(app),
            None if record.is_some() => {}
            _ => return None,
        },
        _ => return None,
    }
    let mut renderer = Renderer::default();
    let mut items = Vec::new();
    if let Some(node) = record {
        let card = if root.has_tag_name("appmsg") {
            chat_history::read(&format!("<msg>{content}</msg>"))
        } else {
            chat_history::read(content)
        }?;
        if let Some(history) = card.history {
            renderer.history(&history);
            // The same upstream tree owns the transcript, UI paths and media eligibility.
            // Read only supplementary mobile fields from the matching XML nodes.
            ItemCollector {
                parsed_bytes: content.len(),
            }
            .collect_embedded(node, &history.items, 0, &mut items);
        }
    }
    let has_entries = !renderer.output.is_empty();
    let transcript = has_entries
        .then(|| {
            let bytes = renderer
                .output
                .strip_suffix(TRUNCATED)
                .unwrap_or(&renderer.output);
            bytes.trim_end().to_owned()
        })
        .filter(|value| !value.is_empty());
    let download = if transcript.is_none() && !renderer.truncated {
        download
    } else {
        None
    };
    Some(ForwardedPreview {
        title: bounded_metadata(app, "title"),
        summary: bounded_metadata(app, "des"),
        transcript,
        items,
        truncated: renderer.truncated,
        download,
    })
}

struct ItemCollector {
    parsed_bytes: usize,
}

fn safe_https_url(raw: Option<String>) -> Option<String> {
    let raw = raw?;
    let trimmed = raw.trim();
    if trimmed.len() <= 2048
        && !trimmed.chars().any(char::is_control)
        && (trimmed.starts_with("https://") || trimmed.starts_with("http://"))
    {
        Some(trimmed.to_owned())
    } else {
        None
    }
}

fn clean_sender_id(raw: Option<String>) -> Option<String> {
    let raw = raw?;
    let trimmed = raw.trim();
    wechat_protocol::ordinary_identity(trimmed).ok()?;
    Some(trimmed.to_owned())
}

fn parse_u64_field(node: Node<'_, '_>, name: &str) -> Option<u64> {
    field(node, name)?.parse::<u64>().ok().filter(|&v| v > 0)
}

impl ItemCollector {
    fn collect_embedded(
        &mut self,
        container: Node<'_, '_>,
        listed: &[ChatHistoryItem],
        depth: usize,
        out: &mut Vec<ForwardedItem>,
    ) {
        if let Some(record) = child(container, "recordinfo") {
            self.collect_record(record, listed, depth, out);
            return;
        }
        let Some(xml) = text(container) else {
            return;
        };
        if xml.len() > MAX_XML_BYTES || self.parsed_bytes + xml.len() > MAX_PARSED_BYTES {
            return;
        }
        self.parsed_bytes += xml.len();
        if let Some(doc) = parse(&xml) {
            self.collect_record(doc.root_element(), listed, depth, out);
        }
    }

    fn collect_record(
        &mut self,
        record: Node<'_, '_>,
        listed: &[ChatHistoryItem],
        depth: usize,
        out: &mut Vec<ForwardedItem>,
    ) {
        if !record.has_tag_name("recordinfo") || record.tag_name().namespace().is_some() {
            return;
        }
        let Some(list) = child(record, "datalist") else {
            return;
        };
        let nodes = list
            .children()
            .filter(|n| n.has_tag_name("dataitem") && n.tag_name().namespace().is_none());
        for (entry, item) in listed.iter().zip(nodes) {
            let path = entry.id.replace('_', ".");
            let data_type = entry.data_type.unwrap_or(1);
            let source_node = child(item, "dataitemsource");
            let sender_name = entry.sender_name.clone();
            let sender_id = clean_sender_id(entry.sender_id.clone().or_else(|| {
                source_node.and_then(|s| field(s, "fromusr").or_else(|| field(s, "username")))
            }));
            let sender_avatar_url = safe_https_url(
                field(item, "sourceheadurl")
                    .or_else(|| source_node.and_then(|s| field(s, "sourceheadurl")))
                    .filter(|u| u.starts_with("https://")),
            );
            let timestamp_text = entry.sent_at_text.clone();
            let timestamp_epoch = entry
                .sent_at_unix
                .and_then(|v| u64::try_from(v).ok())
                .or_else(|| {
                    parse_u64_field(item, "srcMsgCreateTime")
                        .or_else(|| source_node.and_then(|s| parse_u64_field(s, "createTime")))
                        .map(|v| if v > 10_000_000_000 { v / 1000 } else { v })
                });
            let title = entry
                .title
                .as_deref()
                .map(|v| utf8_prefix(v, 4096).to_owned());
            let desc = entry
                .text
                .as_deref()
                .map(|v| utf8_prefix(v, 8192).to_owned());
            let file_ext = entry.file_extension.clone();
            let file_size = entry.advertised_byte_length.filter(|v| *v > 0);
            let link_url = safe_https_url(entry.url.clone().or_else(|| {
                child(item, "weburlitem")
                    .and_then(|w| field(w, "link"))
                    .or_else(|| field(item, "streamweburl"))
            }));
            let has_media = (field(item, "cdndataurl").is_some()
                && field(item, "cdndatakey").is_some())
                || (field(item, "tpdataurl").is_some() && field(item, "tpaeskey").is_some());
            let has_thumb = (field(item, "cdnthumburl").is_some()
                && (field(item, "cdnthumbkey").is_some() || field(item, "cdndatakey").is_some()))
                || (field(item, "tpthumburl").is_some()
                    && (field(item, "tpthumbaeskey").is_some()
                        || field(item, "tpaeskey").is_some()));

            let mut nested_items = Vec::new();
            if let (Some(children), Some(nested)) =
                (entry.items.as_deref(), child(item, "recordxml"))
            {
                self.collect_embedded(nested, children, depth + 1, &mut nested_items);
            }
            out.push(ForwardedItem {
                path,
                depth: depth as u8,
                data_type,
                sender_name,
                sender_id,
                sender_avatar_url,
                timestamp_text,
                timestamp_epoch,
                title,
                desc,
                file_ext,
                file_size,
                link_url,
                has_media,
                has_thumb,
                nested_items,
            });
        }
    }
}

/// Normalize only the mobile envelope and dotted iOS item path. The upstream
/// walker decides which listed item is addressable, including nested histories.
pub fn media_locators(content: &str, item_path: &str) -> Vec<ForwardedMediaLocator> {
    let Some((item, media)) = item_media(content, item_path) else {
        return Vec::new();
    };
    let mut out = Vec::with_capacity(2);
    let mut push =
        |is_thumb, file_id: Option<String>, aes_key, tp_url: Option<String>, expected_bytes| {
            if file_id.is_some() || tp_url.is_some() {
                out.push(ForwardedMediaLocator {
                    data_type: item.data_type.unwrap_or(1),
                    file_id,
                    aes_key,
                    tp_url,
                    expected_bytes,
                    is_thumb,
                    tp_auth_key: media.tp_auth_key.clone(),
                    file_ext: item.file_extension.clone(),
                    title: item.title.clone(),
                });
            }
        };
    push(
        true,
        media.thumb_url,
        media
            .thumb_key
            .or_else(|| media.data_key.clone())
            .or(media.tp_thumb_key)
            .or_else(|| media.tp_data_key.clone()),
        media.tp_thumb_url,
        media.thumb_size,
    );
    push(
        false,
        media.data_url,
        media.data_key.or(media.tp_data_key),
        media.tp_data_url,
        media.data_size,
    );
    out
}

pub fn media_locator(
    content: &str,
    item_path: &str,
    thumbnail: bool,
) -> Option<ForwardedMediaLocator> {
    media_locators(content, item_path)
        .into_iter()
        .find(|m| m.is_thumb == thumbnail)
}

fn item_media(
    content: &str,
    item_path: &str,
) -> Option<(ChatHistoryItem, chat_history::ItemMedia)> {
    if content.len() > MAX_XML_BYTES || item_path.len() > (MAX_DEPTH + 1) * 21 {
        return None;
    }
    let mut path = String::new();
    for (depth, part) in item_path.split('.').enumerate() {
        if depth > MAX_DEPTH || part.is_empty() || !part.bytes().all(|b| b.is_ascii_digit()) {
            return None;
        }
        if depth != 0 {
            path.push('_');
        }
        path.push_str(&part.parse::<usize>().ok()?.to_string());
    }
    let mut trimmed = content.trim_start_matches('\u{feff}').trim_start();
    if let Some(rest) = trimmed
        .strip_prefix("<?xml")
        .filter(|v| v.starts_with(char::is_whitespace))
    {
        trimmed = rest.get(rest.find("?>")? + 2..)?.trim_start();
    }
    while let Some(rest) = trimmed.strip_prefix("<!--") {
        trimmed = rest.get(rest.find("-->")? + 3..)?.trim_start();
    }
    let doc = parse(trimmed)?;
    let root = doc.root_element();
    if root.tag_name().namespace().is_some() {
        return None;
    }
    let mut normalized = std::borrow::Cow::Borrowed(trimmed);
    match root.tag_name().name() {
        "recordinfo" => {
            normalized = format!(
                "<msg><appmsg><type>19</type><recorditem>{trimmed}</recorditem></appmsg></msg>"
            )
            .into();
        }
        "msg" | "appmsg" => {
            let app = if root.has_tag_name("msg") {
                strict_child(root, "appmsg")??
            } else {
                root
            };
            let record = strict_child(app, "recorditem")??;
            if strict_child(app, "type")?.is_none() {
                // Expanded BigXml can omit its outer type.
                normalized
                    .to_mut()
                    .insert_str(record.range().start, "<type>19</type>");
            }
            if root.has_tag_name("appmsg") {
                normalized = format!("<msg>{normalized}</msg>").into();
            }
        }
        _ => return None,
    }
    chat_history::item_media(&normalized, &path)
}

/// Inspect a full received message after the caller strips its verified group
/// envelope, if any. Unknown and conflicting message types are not recognized.
pub fn preview(content: &str) -> Option<ForwardedPreview> {
    inspect(content, false)
}

/// Decode the completed subtype-19 payload of a direct attachment fetch.
/// The native operation may return an app fragment followed by sender metadata.
pub fn expanded(raw: &[u8]) -> Option<ForwardedPreview> {
    if raw.is_empty() || raw.len() > MAX_XML_BYTES {
        return None;
    }
    let text = std::str::from_utf8(raw).ok()?;
    let mut content = text.trim_start_matches('\u{feff}').trim_start();
    if let Some(rest) = content
        .strip_prefix("<?xml")
        .filter(|v| v.starts_with(char::is_whitespace))
    {
        content = rest.get(rest.find("?>")? + 2..)?.trim_start();
    }
    while let Some(rest) = content.strip_prefix("<!--") {
        content = rest.get(rest.find("-->")? + 3..)?.trim_start();
    }
    let full_message = content
        .strip_prefix("<msg")
        .is_some_and(|rest| rest.starts_with('>') || rest.starts_with(char::is_whitespace));
    let standalone = content
        .strip_prefix("<appmsg")
        .is_some_and(|rest| rest.starts_with('>') || rest.starts_with(char::is_whitespace));
    let preview = if full_message {
        inspect(content, true)?
    } else if standalone {
        // Use the real envelope even when the bytes contain trailing sibling metadata.
        inspect(&format!("<msg>{content}</msg>"), true)?
    } else {
        return None;
    };
    preview.transcript.as_ref()?;
    Some(preview)
}

#[cfg(test)]
#[path = "forwarded_tests.rs"]
mod tests;
