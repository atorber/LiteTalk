use super::*;
pub(super) use wechat_ext_compat::xml_read::child as inline_child;

/// Maximum IDs in a single reviewed batch-delete request.
pub const BATCH_DELETE_LIMIT: usize = upstream::DELETE_LIMIT;

/// Maximum items in one reviewed, non-atomic tag addition workflow.
pub const BATCH_TAG_LIMIT: usize = 10;
const MAX_TAGS: usize = 12;

#[derive(Clone, Copy, Debug, Eq, PartialEq, serde::Serialize)]
#[serde(rename_all = "snake_case")]
pub enum FavoriteTagBatchStatus {
    Confirmed,
    Unchanged,
    Rejected,
    NotSubmitted,
    NeedsReview,
}

/// The only supported cloud favorite changes. Every request is scoped to
/// the owning account and called with a pre-handoff confirmation fence.
pub enum Write {
    Delete {
        id: u32,
    },
    Tags {
        id: u32,
        tags: Vec<String>,
    },
    EditText {
        id: u32,
        revised_xml: String,
    },
    EditLink {
        id: u32,
        revised_xml: String,
    },
    /// Register a text-only note after its separate body upload completed.
    SaveNote(std::sync::Arc<UploadedTextNote>),
    SaveLink {
        client_id: String,
        title: String,
        address: String,
        created: u32,
    },
    SaveText {
        client_id: String,
        text: String,
        created: u32,
    },
}

impl Write {
    pub(crate) fn is_inline_save(&self) -> bool {
        matches!(self, Self::SaveText { .. } | Self::SaveLink { .. })
    }

    pub(crate) fn existing_update_id(&self) -> Option<u32> {
        match self {
            Self::Tags { id, .. } | Self::EditText { id, .. } | Self::EditLink { id, .. }
                if *id > 0 =>
            {
                Some(*id)
            }
            _ => None,
        }
    }

    pub(crate) fn matches_existing_update(&self, detail: &Detail, sequence: u32) -> bool {
        if self.existing_update_id() != Some(detail.id)
            || detail.deleted
            || detail.sequence <= sequence
        {
            return false;
        }
        match self {
            Self::Tags { tags, .. } => exact_batch_tags(&detail.content).as_ref() == Some(tags),
            Self::EditText { revised_xml, .. } | Self::EditLink { revised_xml, .. } => {
                super::note_revision::same_update_xml(revised_xml, &detail.content)
            }
            _ => false,
        }
    }

    /// Confirm just the new item acknowledged for this intent. An ID alone
    /// does not prove the service retained the reviewed content and owner.
    pub fn matches_inline_readback(&self, detail: &Detail, id: u32, owner: &str) -> bool {
        self.inline_readback(detail, id, owner).is_some()
    }

    fn inline_readback(&self, detail: &Detail, id: u32, owner: &str) -> Option<()> {
        use roxmltree::{Document, ParsingOptions};
        let (kind, client_id, created) = match self {
            Self::SaveText {
                client_id, created, ..
            } => ("1", client_id, created),
            Self::SaveLink {
                client_id, created, ..
            } => ("5", client_id, created),
            _ => return None,
        };
        if id == 0
            || detail.id != id
            || detail.deleted
            || detail.sequence == 0
            || !(1..=64 * 1024).contains(&detail.content.len())
        {
            return None;
        }
        let doc = Document::parse_with_options(
            std::str::from_utf8(&detail.content).ok()?,
            ParsingOptions {
                allow_dtd: false,
                nodes_limit: 1024,
                ..Default::default()
            },
        )
        .ok()?;
        let root = doc.root_element();
        if root.tag_name().namespace().is_some()
            || !root.has_tag_name("favitem")
            || scope_attribute(root, "type")? != kind
        {
            return None;
        }
        let source = inline_child(root, "source")?;
        if scope_attribute(source, "sourcetype")? != "6"
            || inline_scalar(source, "fromusr")? != owner
            || inline_scalar(source, "createtime")? != created.to_string()
        {
            return None;
        }
        let source_id = inline_source_id(source)?;
        let has_recipient = source
            .children()
            .any(|n| n.is_element() && n.tag_name().name() == "tousr");
        if has_recipient && inline_scalar(source, "tousr")? != owner {
            return None;
        }
        match self {
            Self::SaveText { text, .. } => {
                // Legacy items used the operation ID and always carried both endpoints.
                let standard = text_item(text, owner, *created).source_id();
                if source_id != standard && !(has_recipient && source_id == client_id) {
                    return None;
                }
                normalized_xml_eq(inline_scalar(root, "desc")?, text).then_some(())
            }
            Self::SaveLink { title, address, .. } => {
                if !has_recipient || source_id != client_id {
                    return None;
                }
                let web = inline_child(root, "weburlitem")?;
                (normalized_xml_eq(inline_scalar(root, "title")?, title)
                    && normalized_xml_eq(inline_scalar(web, "pagetitle")?, title)
                    && inline_scalar(source, "link")? == address.as_str()
                    && inline_scalar(web, "clean_url")? == address.as_str())
                .then_some(())
            }
            _ => None,
        }
    }

    // Legacy tag lists replace exact ordered names. Upstream bind_tags instead
    // requires tag IDs and a zero ID would *create* a tag, not look it up.
    pub(crate) fn encode_tags(&self, base: &[u8]) -> Result<Vec<u8>> {
        let base = p::bytes(1, base);
        match self {
            Self::Tags { id, tags } => {
                ensure!(*id != 0, "Invalid favorite id");
                let mut unique = BTreeSet::new();
                ensure!(
                    tags.len() <= MAX_TAGS && tags.iter().all(|t| tag_value(t) && unique.insert(t)),
                    "Invalid favorite tags"
                );
                let mut value = String::new();
                for tag in tags {
                    value.push_str("<tag>");
                    value.push_str(&escape(tag));
                    value.push_str("</tag>");
                }
                let index = p::message(&[p::uint(1, 4), p::uint(2, 0)])?;
                let object = p::message(&[
                    p::bytes(1, b"favitem.taglist"),
                    p::bytes(3, value.as_bytes()),
                    p::uint(4, 1),
                ])?;
                p::message(&[
                    base,
                    p::uint(2, (*id).into()),
                    p::uint(3, 1),
                    p::bytes(4, &index),
                    p::uint(5, 1),
                    p::bytes(6, &object),
                ])
            }
            _ => bail!("Use typed upstream favorite operations"),
        }
    }

    pub(crate) fn inline_request(&self, own: &str) -> Result<upstream::FavoriteAddRequest> {
        match self {
            Self::SaveText {
                client_id,
                text,
                created,
            } => {
                ensure!(
                    text.len() <= 8192 && !text.trim().is_empty() && safe_xml_text(text),
                    "Invalid favorite text"
                );
                validate_save(client_id, own, *created)?;
                let item = text_item(text, own, *created);
                Ok(upstream::FavoriteAddRequest {
                    client_id: client_id.clone(),
                    item_type: item.item_type(),
                    source_type: item.source_type().code(),
                    source_id: item.source_id(),
                    xml: item.xml()?,
                })
            }
            Self::SaveLink {
                client_id,
                title,
                address,
                created,
            } => {
                ensure!(
                    !title.trim().is_empty() && title.len() <= 256 && safe_xml_text(title),
                    "Invalid favorite title"
                );
                let address = favorite_web_address(address)?;
                let title = escape(title);
                let address = escape(&address);
                save_request(
                    client_id,
                    own,
                    *created,
                    FavoriteXmlParts {
                        kind: 5,
                        header: &format!("<title>{title}</title>"),
                        source_content: &format!("<link>{address}</link>"),
                        footer: &format!("<weburlitem><pagetitle>{title}</pagetitle><clean_url>{address}</clean_url></weburlitem>"),
                    },
                )
            }
            _ => bail!("Not an inline favorite"),
        }
    }

    pub(crate) fn decode_tags(&self, raw: &[u8]) -> Result<u32> {
        favorite_write_fields(raw)?;
        match self {
            Self::Tags { id, .. } => Ok(*id),
            _ => bail!("Expected favorite tag update"),
        }
    }
}

fn tag_value(value: &str) -> bool {
    (1..=80).contains(&value.len())
        && value.trim() == value
        && safe_xml_text(value)
        && !value.contains(['\n', '\r', '\t', ',', '，'])
}

fn exact_batch_tag(value: &str) -> bool {
    tag_value(value)
        && !value.chars().any(|ch| {
            ch.is_control()
                || matches!(
                    ch,
                    '\u{061c}' | '\u{200e}' | '\u{200f}' | '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{206f}' | '\u{feff}'
                )
        })
}

pub(crate) fn valid_batch_tag_additions(tags: &[String]) -> bool {
    (1..=MAX_TAGS).contains(&tags.len()) && tags.iter().all(|tag| exact_batch_tag(tag))
}

pub(crate) fn additive_tags(mut tags: Vec<String>, additions: &[String]) -> Option<Vec<String>> {
    for addition in additions {
        if !tags.contains(addition) {
            if tags.len() >= MAX_TAGS {
                return None;
            }
            tags.push(addition.clone());
        }
    }
    Some(tags)
}

/// Prove the exact existing ordered tag strings before using the native
/// full taglist replacement operation. Never treat unsupported metadata as
/// an empty list (notably unresolved tag IDs).
pub fn exact_batch_tags(raw: &[u8]) -> Option<Vec<String>> {
    use roxmltree::{Document, Node, ParsingOptions};
    if !(1..=2 * 1024 * 1024).contains(&raw.len()) {
        return None;
    }
    let doc = Document::parse_with_options(
        std::str::from_utf8(raw).ok()?,
        ParsingOptions {
            allow_dtd: false,
            nodes_limit: 16_384,
            ..Default::default()
        },
    )
    .ok()?;
    let root = doc.root_element();
    if root.tag_name().namespace().is_some() || !root.has_tag_name("favitem") {
        return None;
    }
    fn whitespace(node: Node<'_, '_>) -> bool {
        node.is_text()
            && node.text().is_some_and(|text| {
                text.bytes()
                    .all(|b| matches!(b, b' ' | b'\r' | b'\n' | b'\t'))
            })
    }
    let mut list = None;
    let mut id_list = None;
    for node in root.descendants().filter(Node::is_element) {
        let name = node.tag_name().name();
        if name.eq_ignore_ascii_case("tagidlist") {
            if name != "tagidlist"
                || node.tag_name().namespace().is_some()
                || node.parent() != Some(root)
                || node.attributes().len() != 0
                || !node.children().all(whitespace)
                || id_list.replace(node).is_some()
            {
                return None;
            }
        } else if name.eq_ignore_ascii_case("taglist") {
            if name != "taglist"
                || node.tag_name().namespace().is_some()
                || node.parent() != Some(root)
                || node.attributes().len() != 0
                || list.replace(node).is_some()
            {
                return None;
            }
        } else if name.eq_ignore_ascii_case("tag") && node.parent() == Some(root) {
            return None;
        }
    }
    let mut tags = Vec::new();
    let Some(list) = list else {
        return Some(tags);
    };
    let mut seen = BTreeSet::new();
    for node in list.children() {
        if whitespace(node) {
            continue;
        }
        if tags.len() >= MAX_TAGS
            || !node.is_element()
            || node.tag_name().namespace().is_some()
            || !node.has_tag_name("tag")
            || node.attributes().len() != 0
        {
            return None;
        }
        let mut children = node.children();
        let text = children.next().filter(Node::is_text)?.text()?;
        if children.next().is_some() || !exact_batch_tag(text) || !seen.insert(text) {
            return None;
        }
        tags.push(text.to_owned());
    }
    Some(tags)
}

fn favorite_write_fields(raw: &[u8]) -> Result<Vec<p::Field>> {
    let fields = p::decode(raw)?;
    let base = p::decode(p::data(&fields, 1)?)?;
    wechat_ext_rpc::ExtensionServiceRejected::check(
        wechat_ext_rpc::ExtensionService::Favorites,
        i32_field(&base, 1)?,
    )?;
    Ok(fields)
}

pub(super) fn scope_attribute<'a>(node: roxmltree::Node<'a, '_>, name: &str) -> Option<&'a str> {
    let mut matches = node.attributes().filter(|attr| attr.name() == name);
    let attr = matches.next()?;
    (attr.namespace().is_none() && matches.next().is_none()).then(|| attr.value())
}

pub(super) fn inline_scalar<'a>(parent: roxmltree::Node<'a, '_>, name: &str) -> Option<&'a str> {
    let node = inline_child(parent, name)?;
    let mut children = node.children();
    let text = children.next()?;
    (node.attributes().len() == 0 && text.is_text() && children.next().is_none())
        .then(|| text.text())
        .flatten()
}

pub(super) fn inline_source_id<'a>(source: roxmltree::Node<'a, '_>) -> Option<&'a str> {
    // The standalone request uses a child; the native XML writer can
    // serialize the identity as an attribute. Never accept both or pick a
    // value from a namespaced/duplicate field.
    let has_attribute = source.attributes().any(|attr| attr.name() == "sourceid");
    let has_child = source
        .children()
        .any(|node| node.is_element() && node.tag_name().name() == "sourceid");
    match (has_attribute, has_child) {
        (true, false) => scope_attribute(source, "sourceid"),
        (false, true) => inline_scalar(source, "sourceid"),
        _ => None,
    }
}

fn normalized_xml_eq(read: &str, authored: &str) -> bool {
    read == authored
        || authored.contains('\r') && read == authored.replace("\r\n", "\n").replace('\r', "\n")
}

fn text_item(text: &str, own: &str, created: u32) -> upstream::FavoriteTextItem {
    upstream::FavoriteTextItem {
        text: text.to_owned(),
        own_username: own.to_owned(),
        created_at: created,
    }
}

fn validate_save(client_id: &str, own: &str, created: u32) -> Result<()> {
    ensure!(
        !client_id.is_empty()
            && client_id.len() <= 32
            && client_id.bytes().all(|b| b.is_ascii_digit()),
        "Invalid favorite client id"
    );
    ensure!(
        !own.is_empty() && own.len() <= 256 && safe_xml_text(own) && created != 0,
        "Invalid favorite source"
    );
    Ok(())
}

struct FavoriteXmlParts<'a> {
    kind: u64,
    header: &'a str,
    source_content: &'a str,
    footer: &'a str,
}

fn save_request(
    client_id: &str,
    own: &str,
    created: u32,
    parts: FavoriteXmlParts<'_>,
) -> Result<upstream::FavoriteAddRequest> {
    let FavoriteXmlParts {
        kind,
        header,
        source_content,
        footer,
    } = parts;
    validate_save(client_id, own, created)?;
    let user = escape(own);
    let xml = format!(
        "<favitem type=\"{kind}\" version=\"1\">{header}<source sourcetype=\"6\"><sourceid>{client_id}</sourceid><fromusr>{user}</fromusr><tousr>{user}</tousr>{source_content}<createtime>{created}</createtime></source>{footer}</favitem>"
    );
    Ok(upstream::FavoriteAddRequest {
        client_id: client_id.into(),
        item_type: kind.try_into()?,
        source_type: 6,
        source_id: client_id.into(),
        xml,
    })
}

/// Admit only a normal external HTTP(S) address. No request is made here.
pub fn favorite_web_address(raw: &str) -> Result<String> {
    let scheme = raw.split_once("://").map(|(scheme, _)| scheme);
    ensure!(
        scheme.is_some_and(|value| value.eq_ignore_ascii_case("https") || value.eq_ignore_ascii_case("http"))
            && !raw.contains('\\')
            && !raw.chars().any(|c| c.is_whitespace() || c.is_control() || matches!(c, '\u{061c}' | '\u{200e}' | '\u{200f}' | '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}'))
            && safe_xml_text(raw),
        "Invalid favorite web address"
    );
    let authority = raw
        .split_once("://")
        .unwrap()
        .1
        .split(['/', '?', '#'])
        .next()
        .unwrap_or_default();
    ensure!(
        !authority.is_empty() && !authority.contains('@'),
        "Invalid favorite web authority"
    );
    wechat_ext_compat::media_ext::validate_shared_link_url(raw)?;
    Ok(raw.to_owned())
}

pub(super) fn safe_xml_text(value: &str) -> bool {
    value.chars().all(|c| matches!(c, '\t' | '\n' | '\r' | ' '..='\u{d7ff}' | '\u{e000}'..='\u{fffd}' | '\u{10000}'..='\u{10ffff}'))
}

pub(super) fn escape(text: &str) -> String {
    text.replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
}

#[cfg(test)]
mod inline_tests {
    use super::*;

    #[test]
    fn favorite_text_uses_upstream_source_and_checks_legacy_readback() {
        let own = "wxid_fixture";
        let op = Write::SaveText {
            client_id: "123456".into(),
            text: "hello & <world>".into(),
            created: 123,
        };
        let req = op.inline_request(own).unwrap();
        let standard = text_item("hello & <world>", own, 123);
        assert_eq!(req.client_id, "123456");
        assert_eq!(req.source_id, standard.source_id());
        assert_eq!(req.xml, standard.xml().unwrap());
        let accepts = |xml: &str| {
            op.matches_inline_readback(
                &Detail {
                    id: 1,
                    sequence: 1,
                    updated: 123,
                    deleted: false,
                    content: xml.as_bytes().to_vec(),
                },
                1,
                own,
            )
        };
        assert!(accepts(&req.xml));
        assert!(!accepts(&req.xml.replace(own, "other")));
        assert!(!accepts(&req.xml.replace("hello", "changed")));
        assert!(!accepts(&req.xml.replace(&req.source_id, "123456")));
        assert!(!accepts(
            &req.xml
                .replace("</source>", "<tousr>other</tousr></source>")
        ));
        let legacy = r#"<favitem type="1" version="1"><desc>hello &amp; &lt;world&gt;</desc><source sourcetype="6"><sourceid>123456</sourceid><fromusr>wxid_fixture</fromusr><tousr>wxid_fixture</tousr><createtime>123</createtime></source></favitem>"#;
        assert!(accepts(legacy));
        assert!(!accepts(&legacy.replace("123456", "999999")));
        assert!(!accepts(&legacy.replace("<tousr>wxid_fixture</tousr>", "")));
        let link = Write::SaveLink {
            client_id: "987".into(),
            title: "title".into(),
            address: "https://example.com/".into(),
            created: 123,
        };
        let xml = link.inline_request(own).unwrap().xml;
        let mut row = Detail {
            id: 1,
            sequence: 1,
            updated: 123,
            deleted: false,
            content: xml.as_bytes().to_vec(),
        };
        assert!(link.matches_inline_readback(&row, 1, own));
        row.content = xml.replace("<tousr>wxid_fixture</tousr>", "").into_bytes();
        assert!(!link.matches_inline_readback(&row, 1, own));
    }
}
