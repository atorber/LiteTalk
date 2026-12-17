//! Authorization-bound Saved and pack operations. Keep signed asset URLs and
//! native cursors in Rust; project complete membership without retaining a
//! second settled copy on disk. The Swift journal admits mutations only once.
use crate::guarded_client::NativeClientGuardedExt;
use anyhow::{anyhow, ensure, Result};
use base64::{engine::general_purpose::STANDARD, Engine};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{
    collections::{HashMap, HashSet},
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc,
    },
    time::Duration,
};
use wechat_ext_compat::media_ext::{fetch_ios_sticker_original_async, validate_ios_sticker_url};
use wechat_protocol::{
    custom_stickers::{CustomStickerMutation, CustomStickerPage},
    protobuf,
    sticker_packs::{
        decode_sticker_pack_acquisition, decode_sticker_pack_page, StickerPackDetail,
        StickerPackFeed, StickerPackPage, StickerPackSummary,
    },
    transport::{HttpTransport, ProtocolTransport},
    NativeClient, NativeRequestNotSubmitted,
};

use crate::{pack_archive, stickers, text_send};

/// Recognize only recorded self-addressed service envelopes. Unknown extensions
/// remain unprojected even if a separate startup refresh obtains current lists.
pub(crate) fn supported_sticker_control(
    message: &wechat_protocol::wire::AddMessage,
    own: &str,
) -> bool {
    let parse =
        || -> Result<()> {
            ensure!(
                message.message_type == 10002
                    && message.from == "weixin"
                    && message.to == own
                    && message.created_at > 0,
                "unsupported_sticker_control"
            );
            let xml = std::str::from_utf8(&message.content)?;
            ensure!(
                xml.len() <= 65536
                    && !xml.to_ascii_uppercase().contains("<!DOCTYPE")
                    && !xml.to_ascii_uppercase().contains("<!ENTITY"),
                "unsupported_sticker_control"
            );
            let doc = roxmltree::Document::parse_with_options(
                xml,
                roxmltree::ParsingOptions {
                    allow_dtd: false,
                    nodes_limit: 128,
                    ..Default::default()
                },
            )?;
            ensure!(
                !doc.descendants().any(|n| n.is_comment() || n.is_pi()),
                "unsupported_sticker_control"
            );
            let root = doc.root_element();
            ensure!(
                root.namespaces().len() == 0
                    && root.children().all(|n| n.is_element()
                        || n.is_text() && n.text().is_some_and(|s| s.trim().is_empty())),
                "unsupported_sticker_control"
            );
            let family = root.attribute("type").unwrap_or_default();
            ensure!(
                root.tag_name().name() == "sysmsg"
                    && root.tag_name().namespace().is_none()
                    && root.attributes().len() == 1
                    && matches!(family, "EmojiBackup" | "EmotionBackup"),
                "unsupported_sticker_control"
            );
            let children = root
                .children()
                .filter(|n| n.is_element())
                .collect::<Vec<_>>();
            ensure!(
                children.len() == 1
                    && children[0].tag_name().name() == family
                    && children[0].tag_name().namespace().is_none()
                    && children[0].attributes().len() == 0,
                "unsupported_sticker_control"
            );
            let fields = children[0]
                .children()
                .filter(|n| n.is_element())
                .collect::<Vec<_>>();
            ensure!(
                children[0].children().all(|n| n.is_element()
                    || n.is_text() && n.text().is_some_and(|s| s.trim().is_empty())),
                "unsupported_sticker_control"
            );
            let get = |name: &str| -> Result<roxmltree::Node<'_, '_>> {
                let found = fields
                    .iter()
                    .filter(|n| n.tag_name().name() == name && n.tag_name().namespace().is_none())
                    .collect::<Vec<_>>();
                ensure!(found.len() == 1, "unsupported_sticker_control");
                Ok(*found[0])
            };
            let opcode = get("OpCode")?;
            let device = get("DeviceID")?;
            ensure!(
                opcode.attributes().len() == 0
                    && device.attributes().len() == 0
                    && !opcode.children().any(|n| n.is_element())
                    && !device.children().any(|n| n.is_element()),
                "unsupported_sticker_control"
            );
            let device = device.text().unwrap_or_default();
            ensure!(
                device.len() == 32
                    && device
                        .bytes()
                        .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b)),
                "unsupported_sticker_control"
            );
            match (family, opcode.text().unwrap_or_default()) {
                ("EmojiBackup", "3") => ensure!(fields.len() == 2, "unsupported_sticker_control"),
                ("EmojiBackup", "2") => {
                    ensure!(fields.len() == 3, "unsupported_sticker_control");
                    let id = get("EmojiMd5")?;
                    let text = id.text().unwrap_or_default();
                    ensure!(
                        !id.children().any(|n| n.is_element())
                            && text.len() == 32
                            && text
                                .bytes()
                                .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b)),
                        "unsupported_sticker_control"
                    );
                    let allowed = [
                        "aeskey",
                        "attachedtext",
                        "attachedtextcolor",
                        "cdnurl",
                        "designerid",
                        "encrypturl",
                        "externmd5",
                        "externurl",
                        "lensid",
                        "productid",
                        "thumburl",
                    ];
                    ensure!(
                        id.attributes().len() == allowed.len()
                            && id.attributes().all(|a| a.namespace().is_none()
                                && allowed.contains(&a.name())
                                && a.value().is_empty()),
                        "unsupported_sticker_control"
                    );
                }
                ("EmotionBackup", "1" | "2") => {
                    ensure!(fields.len() == 3, "unsupported_sticker_control");
                    let product = get("ProductID")?;
                    let id = product.text().unwrap_or_default();
                    ensure!(
                        product.attributes().len() == 0
                            && !product.children().any(|n| n.is_element())
                            && !id.is_empty()
                            && id.len() <= 1024
                            && !id.chars().any(char::is_control),
                        "unsupported_sticker_control"
                    );
                }
                _ => anyhow::bail!("unsupported_sticker_control"),
            }
            Ok(())
        };
    parse().is_ok()
}

const PAGE_LIMIT: usize = 16;
const ITEM_LIMIT: usize = 1_024;
const BUILTIN: &str = "com.tencent.xin.emoticon.tusiji";

#[derive(Deserialize)]
#[serde(tag = "command", rename_all = "snake_case", deny_unknown_fields)]
pub(crate) enum Command {
    Saved {},
    Reconcile {},
    Packs {
        added: bool,
        #[serde(default)]
        more: bool,
    },
    Detail {
        pack: String,
    },
    MoveSaved {
        operation: String,
        id: String,
        anchor: Option<String>,
        expected_order: Option<Vec<String>>,
    },
    RemoveSaved {
        operation: String,
        id: String,
        expected_order: Option<Vec<String>>,
    },
    SaveReceived {
        operation: String,
        id: String,
        thread: String,
        server_id: String,
        packet: String,
    },
    FinishArchive {
        pack: String,
        operation: String,
    },
    SetPack {
        operation: String,
        pack: String,
        added: bool,
    },
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Asset {
    id: String,
    pack: Option<String>,
    #[serde(default)]
    pack_icon: bool,
}

#[derive(Clone, Default, PartialEq, Eq)]
struct SavedStickerSource {
    original_url: Option<String>,
    thumbnail_url: Option<String>,
    encrypted_url: Option<String>,
    aes_key: Option<String>,
    extern_url: Option<String>,
    extern_md5: Option<String>,
    product_id: Option<String>,
}

impl SavedStickerSource {
    fn from_meta(row: &wechat_protocol::custom_stickers::CustomStickerMetadata) -> Option<Self> {
        let valid_url = |u: &Option<String>| {
            u.as_ref()
                .map(|s| s.trim().to_owned())
                .filter(|s| validate_ios_sticker_url(s).is_ok())
        };
        let extra = wechat_ext_compat::media_ext::sticker_sources(row);
        let source = Self {
            original_url: valid_url(&row.original_url),
            thumbnail_url: valid_url(&row.thumbnail_url),
            encrypted_url: valid_url(&extra.encrypt_url),
            aes_key: extra.aes_key,
            extern_url: valid_url(&extra.extern_url),
            extern_md5: extra.extern_md5,
            product_id: extra
                .product_id
                .map(|s| s.trim().to_owned())
                .filter(|s| valid_product(s) && s != BUILTIN),
        };
        (source.original_url.is_some()
            || source.extern_url.is_some()
            || (source.encrypted_url.is_some() && source.aes_key.is_some())
            || source.thumbnail_url.is_some()
            || source.product_id.is_some())
        .then_some(source)
    }
}

#[derive(Default)]
struct Saved {
    order: Vec<String>,
    version: Option<String>,
    urls: HashMap<String, SavedStickerSource>,
}

impl Saved {
    fn take(&mut self, page: CustomStickerPage) -> Result<Option<(u32, Vec<u8>)>> {
        for id in page.ids {
            ensure!(
                self.order.len() < ITEM_LIMIT && valid_digest(&id) && !self.order.contains(&id),
                "Saved list inconsistent"
            );
            self.order.push(id);
        }
        for row in page.metadata {
            if let Some(source) = SavedStickerSource::from_meta(&row) {
                if self.urls.len() < ITEM_LIMIT {
                    self.urls.insert(row.id, source);
                }
            }
        }
        if page.complete {
            self.version = page.version.filter(|s| !s.is_empty());
            self.urls.retain(|id, _| self.order.contains(id));
            return Ok(None);
        }
        let next_index = match page.next_index {
            Some(index) => index,
            // The service can send an opaque continuation without the numeric index.
            None if !page.next_data.is_empty() => 0,
            None => return Err(anyhow!("Saved cursor unavailable")),
        };
        Ok(Some((next_index, page.next_data)))
    }

    fn projection(&self) -> Value {
        json!({"saved":self.order})
    }

    fn matches_expected(&self, expected: Option<&[String]>) -> bool {
        expected.is_none_or(|order| order == self.order)
    }

    fn satisfies(&self, id: &str, action: &CustomStickerMutation) -> bool {
        match action {
            CustomStickerMutation::Add => self.order.iter().any(|s| s == id),
            CustomStickerMutation::Remove => self.order.iter().all(|s| s != id),
            CustomStickerMutation::First => self.order.first().is_some_and(|s| s == id),
            CustomStickerMutation::After { anchor, .. } => {
                self.order.windows(2).any(|p| p[0] == *anchor && p[1] == id)
            }
        }
    }
}

#[derive(Clone, Default)]
struct Packs {
    list: Vec<StickerPackSummary>,
    icons: HashMap<String, String>,
}

impl Packs {
    fn take(&mut self, page: StickerPackPage) -> Result<Option<Vec<u8>>> {
        ensure!(!page.restart, "Pack feed reset required");
        for mut item in page.items {
            if item.id == BUILTIN {
                continue;
            }
            ensure!(
                self.list.len() < ITEM_LIMIT && valid_product(&item.id) && !self.contains(&item.id),
                "Pack feed inconsistent"
            );
            let icon = [item.icon_url.as_str(), item.cover_url.as_str()]
                .into_iter()
                .find(|u| !u.is_empty() && validate_ios_sticker_url(u).is_ok())
                .map(str::to_owned);
            if let Some(url) = icon {
                if self.icons.len() < ITEM_LIMIT {
                    self.icons.insert(item.id.clone(), url);
                }
            }
            // Membership needs only display metadata and the product ID.
            item.name = display(&item.name, 128);
            item.description = display(&item.description, 512);
            item.icon_url = String::new();
            item.cover_url = String::new();
            item.raw = Vec::new();
            self.list.push(item);
        }
        if page.complete {
            return Ok(None);
        }
        ensure!(!page.next_cursor.is_empty(), "Missing pack cursor");
        Ok(Some(page.next_cursor))
    }
    fn contains(&self, id: &str) -> bool {
        self.list.iter().any(|p| p.id == id)
    }
    fn projection(&self, added: bool, complete: bool, now: u32) -> Value {
        json!({"packs": self.list.iter().map(|p| summary(p, now, self.icons.contains_key(&p.id))).collect::<Vec<_>>(), "addedFeed":added, "complete":complete})
    }
}

#[derive(Clone)]
struct Catalog {
    packs: Packs,
    cursor: Option<Vec<u8>>,
    visited: HashSet<Vec<u8>>,
}

impl Default for Catalog {
    fn default() -> Self {
        Self {
            packs: Packs::default(),
            cursor: Some(vec![]),
            visited: HashSet::new(),
        }
    }
}

impl Catalog {
    async fn next(mut self, client: &NativeClient, permit: &impl Fn() -> bool) -> Result<Self> {
        for _ in 0..4 {
            let Some(cursor) = self.cursor.take() else {
                break;
            };
            fresh(permit)?;
            ensure!(
                self.visited.len() < 64 && self.visited.insert(cursor.clone()),
                "Catalog cursor repeated"
            );
            let raw = client
                .sticker_pack_page_raw(StickerPackFeed::Catalog, &cursor)
                .await?;
            let page = decode_sticker_pack_page(&raw)?;
            fresh(permit)?;
            self.cursor = self.packs.take(page)?;
            ensure!(
                self.cursor
                    .as_ref()
                    .is_none_or(|c| !self.visited.contains(c)),
                "Catalog cursor did not advance"
            );
        }
        Ok(self)
    }
}

fn valid_digest(id: &str) -> bool {
    // Saved ordering and write intents require the already-canonical form.
    wechat_protocol::StickerId::parse(id).is_ok_and(|parsed| parsed.as_str() == id)
}

fn valid_product(id: &str) -> bool {
    id.trim() == id && wechat_protocol::StickerPackId::parse(id).is_ok()
}

fn eligible(summary: &StickerPackSummary, now: u32) -> bool {
    summary.id != BUILTIN
        && summary.pack_type & 4 != 0
        && summary.flags & 8 == 0
        && (summary.expiry == 0 || summary.expiry > now)
}

fn display(value: &str, max: usize) -> String {
    value
        .chars()
        .filter(|c| !c.is_control())
        .take(max)
        .collect()
}

fn summary(meta: &StickerPackSummary, now: u32, has_icon: bool) -> Value {
    json!({
        "id": meta.id,
        "name": display(&meta.name, 128),
        "caption": display(&meta.description, 512),
        "eligible": eligible(meta, now),
        "hasIcon": has_icon
    })
}

fn detail(
    value: &StickerPackDetail,
    added: bool,
    now: u32,
    captions: &HashMap<String, String>,
) -> Value {
    let has_icon = [&value.summary.icon_url, &value.summary.cover_url]
        .into_iter()
        .any(|u| !u.is_empty() && validate_ios_sticker_url(u).is_ok());
    json!({"detail":summary(&value.summary,now,has_icon),"isAdded":added,
        "entries":value.items.iter().filter(|item| valid_digest(&item.id)).map(|item| {
            json!({
                "id": item.id,
                "isLoadable": validate_ios_sticker_url(&item.original_url).is_ok(),
                "caption": captions.get(&item.id)
            })
        }).collect::<Vec<_>>()})
}

async fn pack_captions(
    client: &NativeClient,
    pack: &str,
    ids: &[String],
) -> HashMap<String, String> {
    client
        .sticker_pack_captions(pack)
        .await
        .ok()
        .map(|caption| {
            caption
                .items
                .into_iter()
                .filter_map(|entry| {
                    if !ids.contains(&entry.id) {
                        return None;
                    }
                    let preferred = |prefix: &str| {
                        entry
                            .captions
                            .iter()
                            .find(|(lang, _)| lang.starts_with(prefix))
                    };
                    let (_, text) = preferred("zh")
                        .or_else(|| preferred("en"))
                        .or_else(|| entry.captions.first())?;
                    Some((entry.id, display(text, 80)))
                })
                .collect()
        })
        .unwrap_or_default()
}

fn require_added_pack(added: &Packs, pack: &str) -> Result<()> {
    ensure!(pack != BUILTIN && added.contains(pack), "Pack is not added");
    Ok(())
}

async fn restore_pack_items(
    detail: &StickerPackDetail,
    http: &dyn HttpTransport,
    permit: &impl Fn() -> bool,
) -> Result<Vec<pack_archive::RestoredItem>> {
    ensure!(
        (1..=pack_archive::MAX_ITEMS).contains(&detail.items.len()),
        "Invalid pack item count"
    );
    let mut seen = HashSet::new();
    for item in &detail.items {
        ensure!(
            valid_digest(&item.id) && seen.insert(item.id.as_str()),
            "Invalid pack item identity"
        );
        validate_ios_sticker_url(&item.original_url)?;
    }
    let mut remaining = pack_archive::MAX_PAYLOAD;
    let mut items = Vec::with_capacity(detail.items.len());
    for item in &detail.items {
        fresh(permit)?;
        let http = stickers::BoundedRead {
            inner: http,
            exact_length: remaining.min(stickers::MAX_DOWNLOAD),
        };
        let (original, _) =
            fetch_ios_sticker_original_async(&item.original_url, &item.id, &http, |_, _| {
                fresh(permit)
            })
            .await?;
        fresh(permit)?;
        let thumbnail =
            stickers::still_preview(&original).map_err(|_| anyhow!("Cannot preview pack item"))?;
        // The first thumbnail is also the icon in the private cache bundle.
        let cost = original.len() + thumbnail.len() * if items.is_empty() { 2 } else { 1 };
        remaining = remaining
            .checked_sub(cost)
            .ok_or_else(|| anyhow!("Pack exceeds mobile cache budget"))?;
        items.push(pack_archive::RestoredItem {
            id: item.id.clone(),
            original,
            thumbnail,
        });
    }
    Ok(items)
}

fn fresh(permit: &impl Fn() -> bool) -> Result<()> {
    ensure!(permit(), "Sticker authorization ended");
    Ok(())
}

fn guarded(permit: impl Fn() -> bool) -> Result<()> {
    fresh(&permit).map_err(|error| error.context(NativeRequestNotSubmitted))
}

async fn read_saved<P>(client: &NativeClient, permit: &P) -> Result<Saved>
where
    P: Fn() -> bool + Clone + Send + 'static,
{
    let mut saved = Saved::default();
    let mut cursor = (0, vec![]);
    let mut visited = HashSet::new();
    for _ in 0..PAGE_LIMIT {
        fresh(permit)?;
        ensure!(visited.insert(cursor.clone()), "Saved cursor repeated");
        let fence = permit.clone();
        let page = client
            .custom_sticker_page_guarded(cursor.0, &cursor.1, move || guarded(fence))
            .await?;
        fresh(permit)?;
        let Some(next) = saved.take(page)? else {
            return Ok(saved);
        };
        cursor = next;
    }
    Err(anyhow!("Saved list exceeds mobile read budget"))
}

async fn preload_saved_metadata<P>(
    client: &NativeClient,
    saved: &mut Saved,
    prior: Option<&HashMap<String, SavedStickerSource>>,
    permit: &P,
) where
    P: Fn() -> bool,
{
    if let Some(prior_urls) = prior {
        for id in &saved.order {
            if let Some(src) = prior_urls.get(id) {
                if saved.urls.len() < ITEM_LIMIT {
                    saved.urls.entry(id.clone()).or_insert_with(|| src.clone());
                }
            }
        }
    }
    let missing: Vec<String> = saved
        .order
        .iter()
        .filter(|id| !saved.urls.contains_key(*id))
        .take(ITEM_LIMIT)
        .cloned()
        .collect();
    for batch in missing.chunks(100) {
        let rows = match stickers::metadata(client, batch, permit).await {
            Ok(rows) => rows,
            Err(stickers::ReadError::Cancelled) => break,
            Err(_) => continue,
        };
        for row in rows {
            if saved.urls.len() >= ITEM_LIMIT {
                break;
            }
            if let Some(source) = SavedStickerSource::from_meta(&row) {
                saved.urls.insert(row.id, source);
            }
        }
    }
}

async fn read_added(client: &NativeClient, permit: &impl Fn() -> bool) -> Result<Packs> {
    let mut packs = Packs::default();
    let mut cursor = vec![];
    let mut visited = HashSet::new();
    for _ in 0..PAGE_LIMIT {
        fresh(permit)?;
        ensure!(visited.insert(cursor.clone()), "Added pack cursor repeated");
        let raw = client
            .sticker_pack_page_raw(StickerPackFeed::Added, &cursor)
            .await?;
        let page = decode_sticker_pack_page(&raw)?;
        fresh(permit)?;
        let Some(next) = packs.take(page)? else {
            return Ok(packs);
        };
        cursor = next;
    }
    Err(anyhow!("Added pack list exceeds mobile read budget"))
}

fn status(value: &str) -> Value {
    json!({"mutation":value})
}

fn receipt(raw: &Result<Vec<u8>>) -> &'static str {
    match raw {
        Ok(raw) if raw.len() <= 65_536 => {
            match protobuf::decode(raw).and_then(|fields| protobuf::base_code(&fields)) {
                Ok(0) => "accepted",
                Ok(_) => "rejected",
                Err(_) => "needs_review",
            }
        }
        Err(err) if err.is::<NativeRequestNotSubmitted>() => "not_submitted",
        _ => "needs_review",
    }
}

#[derive(Default)]
pub(crate) struct Library {
    saved: Option<Saved>,
    catalog: Catalog,
    added: Packs,
    added_known: bool,
    pack_icons: HashMap<String, String>,
    details: HashMap<String, HashMap<String, String>>,
    attempted: HashSet<String>,
    archives: HashMap<String, pack_archive::Work>,
}

impl Library {
    fn admit(&mut self, id: &str) -> bool {
        text_send::client_id(id.as_bytes()) != 0
            && self.attempted.len() < ITEM_LIMIT
            && self.attempted.insert(id.into())
    }

    fn known_pack(&self, id: &str) -> bool {
        valid_product(id) && (self.catalog.packs.contains(id) || self.added.contains(id))
    }

    pub(crate) async fn request<P>(
        &mut self,
        client: &NativeClient,
        transport: &ProtocolTransport,
        account: &str,
        action: Command,
        allowed: Arc<AtomicBool>,
        lease: P,
    ) -> Result<Value>
    where
        P: Fn() -> bool + Clone + Send + 'static,
    {
        let permit = move || lease() && allowed.load(Ordering::Acquire);
        let now = transport.clock.unix_time_secs()?;
        fresh(&permit)?;
        match action {
            Command::Reconcile {} => {
                let mut saved = read_saved(client, &permit).await?;
                preload_saved_metadata(
                    client,
                    &mut saved,
                    self.saved.as_ref().map(|s| &s.urls),
                    &permit,
                )
                .await;
                let added = read_added(client, &permit).await?;
                fresh(&permit)?;
                let mut result = added.projection(true, true, now);
                result["saved"] = saved.projection()["saved"].clone();
                self.saved = Some(saved);
                self.added = added;
                self.added_known = true;
                Ok(result)
            }
            Command::Saved {} => {
                let mut snapshot = read_saved(client, &permit).await?;
                preload_saved_metadata(
                    client,
                    &mut snapshot,
                    self.saved.as_ref().map(|s| &s.urls),
                    &permit,
                )
                .await;
                let result = snapshot.projection();
                self.saved = Some(snapshot);
                Ok(result)
            }
            Command::Packs { added, more } => {
                if added {
                    ensure!(!more, "Added feed must be read as a complete snapshot");
                    let packs = read_added(client, &permit).await?;
                    let result = packs.projection(true, true, now);
                    self.added = packs;
                    self.added_known = true;
                    Ok(result)
                } else {
                    let seed = if more {
                        self.catalog.clone()
                    } else {
                        Catalog::default()
                    };
                    let catalog = seed.next(client, &permit).await?;
                    let result = catalog
                        .packs
                        .projection(false, catalog.cursor.is_none(), now);
                    self.catalog = catalog;
                    Ok(result)
                }
            }
            Command::Detail { pack } => {
                ensure!(self.known_pack(&pack), "Unknown pack");
                if !self.added_known {
                    self.added = read_added(client, &permit).await?;
                    self.added_known = true;
                }
                let card = client.sticker_pack_detail(&pack).await?;
                fresh(&permit)?;
                ensure!(card.items.len() <= ITEM_LIMIT, "Too many pack entries");
                if let Some(icon) = [
                    card.summary.icon_url.as_str(),
                    card.summary.cover_url.as_str(),
                ]
                .into_iter()
                .find(|u| !u.is_empty() && validate_ios_sticker_url(u).is_ok())
                {
                    if self.pack_icons.len() >= ITEM_LIMIT {
                        self.pack_icons.clear();
                    }
                    self.pack_icons.insert(pack.clone(), icon.to_owned());
                }
                let item_ids: Vec<String> = card
                    .items
                    .iter()
                    .filter(|item| valid_digest(&item.id))
                    .map(|item| item.id.clone())
                    .collect();
                let captions = pack_captions(client, &pack, &item_ids).await;
                fresh(&permit)?;
                let mapped = detail(&card, self.added.contains(&pack), now, &captions);
                if self.details.len() >= 16 {
                    self.details.clear();
                }
                let assets = card
                    .items
                    .into_iter()
                    .filter(|item| {
                        valid_digest(&item.id)
                            && validate_ios_sticker_url(&item.original_url).is_ok()
                    })
                    .map(|item| (item.id, item.original_url))
                    .collect();
                self.details.insert(pack, assets);
                Ok(mapped)
            }
            Command::MoveSaved {
                operation,
                id,
                anchor,
                expected_order,
            } => {
                if !self
                    .saved
                    .as_ref()
                    .is_some_and(|list| list.order.contains(&id))
                {
                    return Ok(status("not_submitted"));
                }
                let Ok(list) = read_saved(client, &permit).await else {
                    return Ok(status("not_submitted"));
                };
                if !list.matches_expected(expected_order.as_deref()) {
                    let projection = list.projection();
                    self.saved = Some(list);
                    return Ok(with_status(projection, "not_submitted"));
                }
                if !list.order.contains(&id) {
                    return Ok(status("not_submitted"));
                }
                let action = if let Some(anchor) = anchor {
                    if anchor == id || !list.order.contains(&anchor) {
                        return Ok(status("not_submitted"));
                    }
                    let Some(version) = list.version.clone() else {
                        return Ok(status("not_submitted"));
                    };
                    CustomStickerMutation::After {
                        anchor,
                        version,
                        update_id: format!("aw_{operation}"),
                    }
                } else {
                    CustomStickerMutation::First
                };
                Ok(self
                    .change_saved(client, &operation, &id, action, list, permit)
                    .await)
            }
            Command::RemoveSaved {
                operation,
                id,
                expected_order,
            } => {
                if !self
                    .saved
                    .as_ref()
                    .is_some_and(|list| list.order.contains(&id))
                {
                    return Ok(status("not_submitted"));
                }
                let Ok(list) = read_saved(client, &permit).await else {
                    return Ok(status("not_submitted"));
                };
                if !list.matches_expected(expected_order.as_deref()) {
                    let projection = list.projection();
                    self.saved = Some(list);
                    return Ok(with_status(projection, "not_submitted"));
                }
                Ok(self
                    .change_saved(
                        client,
                        &operation,
                        &id,
                        CustomStickerMutation::Remove,
                        list,
                        permit,
                    )
                    .await)
            }
            Command::SaveReceived {
                operation,
                id,
                thread,
                server_id,
                packet,
            } => {
                if !valid_digest(&id) || packet.len() > stickers::MAX_PACKET.div_ceil(3) * 4 {
                    return Ok(status("not_submitted"));
                }
                let Ok(packet) = STANDARD.decode(packet) else {
                    return Ok(status("not_submitted"));
                };
                let Some(desc) = stickers::original_for(&packet, account, &thread, &server_id)
                else {
                    return Ok(status("not_submitted"));
                };
                if desc.identity() != id {
                    return Ok(status("not_submitted"));
                }
                let Ok(list) = read_saved(client, &permit).await else {
                    return Ok(status("not_submitted"));
                };
                if !list.order.contains(&id) {
                    if !desc
                        .download(&*transport.http, &*transport.clock, &permit)
                        .await
                        .is_ok_and(|bytes| stickers::valid_image(&bytes, false))
                        || !permit()
                    {
                        return Ok(status("not_submitted"));
                    }
                }
                Ok(self
                    .change_saved(
                        client,
                        &operation,
                        &id,
                        CustomStickerMutation::Add,
                        list,
                        permit,
                    )
                    .await)
            }
            Command::FinishArchive { pack, operation } => {
                if self
                    .archives
                    .get(&operation)
                    .is_some_and(|work| work.pack == pack)
                {
                    self.archives.remove(&operation);
                }
                Ok(json!({}))
            }
            Command::SetPack {
                operation,
                pack,
                added,
            } => {
                if !self.known_pack(&pack) {
                    return Ok(status("not_submitted"));
                }
                let Ok(list) = read_added(client, &permit).await else {
                    return Ok(status("not_submitted"));
                };
                if list.contains(&pack) == added {
                    let payload = list.projection(true, true, now);
                    self.added = list;
                    self.added_known = true;
                    return Ok(with_status(payload, "accepted"));
                }
                let Ok(card) = client.sticker_pack_detail(&pack).await else {
                    return Ok(status("not_submitted"));
                };
                let now = transport.clock.unix_time_secs()?;
                if card.summary.id != pack
                    || !eligible(&card.summary, now)
                    || !permit()
                    || !self.admit(&operation)
                {
                    return Ok(status("not_submitted"));
                }
                if added {
                    let fence = permit.clone();
                    let grant = client
                        .acquire_sticker_pack_guarded(&pack, move || guarded(fence))
                        .await;
                    let state = receipt(&grant);
                    if state != "accepted" {
                        return Ok(status(state));
                    }
                    if !grant.is_ok_and(|raw| decode_sticker_pack_acquisition(&raw).is_ok())
                        || !permit()
                    {
                        return Ok(status("needs_review"));
                    }
                }
                let fence = permit.clone();
                let outcome = receipt(
                    &client
                        .set_sticker_pack_membership_guarded(&pack, added, move || guarded(fence))
                        .await,
                );
                if outcome != "accepted" {
                    // An accepted grant is already a remote side effect.
                    return Ok(status(if added { "needs_review" } else { outcome }));
                }
                let Ok(list) = read_added(client, &permit).await else {
                    return Ok(status("needs_review"));
                };
                let state = if list.contains(&pack) == added {
                    "accepted"
                } else {
                    "needs_review"
                };
                let payload = list.projection(true, true, now);
                self.added = list;
                self.added_known = true;
                Ok(with_status(payload, state))
            }
        }
    }

    pub(crate) async fn download_archive<P>(
        &mut self,
        client: &NativeClient,
        transport: &ProtocolTransport,
        account: &str,
        request: pack_archive::Download,
        direct_cdn: bool,
        permit: P,
    ) -> Result<Vec<u8>>
    where
        P: Fn() -> bool + Clone + Send + Sync + 'static,
    {
        let pack = &request.pack;
        let operation = &request.operation;
        let reply = |kind| pack_archive::status(account, pack, operation, kind);
        if !pack_archive::valid_archive_product(pack) || !permit() || !self.known_pack(pack) {
            return reply(if request.resume {
                "needs_review"
            } else {
                "not_submitted"
            });
        }
        if request.restore_only {
            if request.resume
                || self.archives.contains_key(operation)
                || text_send::client_id(operation.as_bytes()) == 0
            {
                return reply("not_submitted");
            }
            // This is a separate read-only path: never fall through to a free
            // activation if membership is stale or cannot be confirmed.
            let restore = async {
                require_added_pack(&read_added(client, &permit).await?, pack)?;
                fresh(&permit)?;
                let detail = client.sticker_pack_detail(pack).await?;
                fresh(&permit)?;
                ensure!(detail.summary.id == *pack, "Pack identity changed");
                let items = restore_pack_items(&detail, &*transport.http, &permit).await?;
                let ids = items.iter().map(|item| item.id.clone()).collect::<Vec<_>>();
                let captions = pack_captions(client, pack, &ids).await;
                require_added_pack(&read_added(client, &permit).await?, pack)?;
                fresh(&permit)?;
                pack_archive::restored_bundle(account, pack, operation, &items, &captions)
            };
            return match tokio::time::timeout(Duration::from_secs(85), restore).await {
                Ok(Ok(wire)) if permit() => Ok(wire),
                _ => reply("not_submitted"),
            };
        }
        if request.resume {
            if self
                .archives
                .get(operation)
                .is_none_or(|work| work.pack != *pack)
            {
                return reply("needs_review");
            }
        } else {
            if self.archives.len() >= 8 || self.archives.contains_key(operation) {
                return reply("not_submitted");
            }
            let detail = match client.sticker_pack_detail(pack).await {
                Ok(detail)
                    if detail.summary.id == *pack
                        && eligible(&detail.summary, transport.clock.unix_time_secs()?)
                        && !detail.items.is_empty()
                        && detail.items.len() <= pack_archive::MAX_ITEMS =>
                {
                    detail
                }
                _ => return reply("not_submitted"),
            };
            if !permit() {
                return reply("not_submitted");
            }
            let expires = detail.summary.expiry;
            let ids = detail
                .items
                .into_iter()
                .map(|item| item.id)
                .collect::<Vec<_>>();
            if !ids.iter().all(|id| valid_digest(id)) {
                return reply("not_submitted");
            }
            let captions = pack_captions(client, pack, &ids).await;
            if !permit() || !self.admit(operation) {
                return reply("not_submitted");
            }
            let fence = permit.clone();
            let grant = client
                .acquire_sticker_pack_guarded(pack, move || guarded(fence))
                .await;
            let state = receipt(&grant);
            if state != "accepted" {
                return reply(state);
            }
            let Ok(locator) = grant.and_then(|raw| decode_sticker_pack_acquisition(&raw)) else {
                return reply("needs_review");
            };
            self.archives.insert(
                operation.into(),
                pack_archive::Work {
                    pack: pack.clone(),
                    locator,
                    ids,
                    captions,
                    expires,
                },
            );
        }
        if !permit() {
            return reply("needs_review");
        }
        let Some(work) = self.archives.get(operation) else {
            return reply("needs_review");
        };
        if work.expires != 0 && work.expires <= transport.clock.unix_time_secs()? {
            return reply("needs_review");
        }
        let fence = permit.clone();
        let Ok(config) = client.cdn_config_guarded(move || guarded(fence)).await else {
            return reply("resume_available");
        };
        if !permit() {
            return reply("needs_review");
        }
        let fence = direct_cdn
            .then(|| std::sync::Arc::new(permit.clone()) as crate::native_transport::CdnFence);
        let Ok(Ok(bytes)) = tokio::time::timeout(
            Duration::from_secs(55),
            pack_archive::download(work, config, transport, fence, &permit),
        )
        .await
        else {
            return reply("resume_available");
        };
        if !permit() {
            return reply("needs_review");
        }
        match pack_archive::verified_bundle(
            &bytes,
            account,
            pack,
            operation,
            &work.ids,
            &work.captions,
        ) {
            Ok(wire) if permit() => Ok(wire),
            _ => reply("resume_available"),
        }
    }

    /// A prepared sticker must be uploaded before requesting Saved membership.
    /// An uncertain chunk or mutation never starts a second upload.
    pub(crate) async fn save_prepared<P>(
        &mut self,
        client: &NativeClient,
        operation: &str,
        id: &str,
        gif: &[u8],
        permit: P,
    ) -> Value
    where
        P: Fn() -> bool + Clone + Send + 'static,
    {
        if !permit()
            || !valid_digest(id)
            || !stickers::valid_maker_image(gif)
            || stickers::digest(gif) != id
            || text_send::client_id(operation.as_bytes()) == 0
        {
            return status("not_submitted");
        }
        if self.attempted.contains(operation) {
            return status("needs_review");
        }
        let Ok(saved) = read_saved(client, &permit).await else {
            return status("not_submitted");
        };
        if saved.satisfies(id, &CustomStickerMutation::Add) {
            let projection = saved.projection();
            self.saved = Some(saved);
            return with_status(projection, "accepted");
        }
        if !permit() || !self.admit(operation) {
            return status("not_submitted");
        }
        let budget = gif
            .len()
            .div_ceil(wechat_protocol::sticker_upload::STICKER_UPLOAD_CHUNK_BYTES)
            * 2
            + 1;
        let mut offset = 0u32;
        for _ in 0..budget {
            if !permit() {
                return status(if offset == 0 {
                    "not_submitted"
                } else {
                    "needs_review"
                });
            }
            let fence = permit.clone();
            let ack = client
                .upload_sticker_chunk_guarded(gif, offset, move || guarded(fence))
                .await;
            match ack {
                Ok(reply)
                    if reply.total_bytes as usize == gif.len()
                        && reply.next_offset > offset
                        && reply.next_offset <= reply.total_bytes =>
                {
                    offset = reply.next_offset;
                    if offset == reply.total_bytes {
                        return self
                            .apply_saved(client, id, CustomStickerMutation::Add, permit, true)
                            .await;
                    }
                }
                Err(err) if offset == 0 && err.is::<NativeRequestNotSubmitted>() => {
                    return status("not_submitted")
                }
                _ => return status("needs_review"),
            }
        }
        status("needs_review")
    }

    async fn change_saved<P>(
        &mut self,
        client: &NativeClient,
        operation: &str,
        id: &str,
        action: CustomStickerMutation,
        list: Saved,
        permit: P,
    ) -> Value
    where
        P: Fn() -> bool + Clone + Send + 'static,
    {
        if list.satisfies(id, &action) {
            let snapshot = list.projection();
            self.saved = Some(list);
            return with_status(snapshot, "accepted");
        }
        if !permit() || !self.admit(operation) {
            return status("not_submitted");
        }
        self.apply_saved(client, id, action, permit, false).await
    }

    async fn apply_saved<P>(
        &mut self,
        client: &NativeClient,
        id: &str,
        action: CustomStickerMutation,
        permit: P,
        already_uploaded: bool,
    ) -> Value
    where
        P: Fn() -> bool + Clone + Send + 'static,
    {
        if !permit() {
            return status(if already_uploaded {
                "needs_review"
            } else {
                "not_submitted"
            });
        }
        let fence = permit.clone();
        let outcome = receipt(
            &client
                .mutate_custom_sticker_guarded(id, &action, move || guarded(fence))
                .await,
        );
        if outcome != "accepted" {
            return status(if already_uploaded && outcome == "not_submitted" {
                "needs_review"
            } else {
                outcome
            });
        }
        let Ok(fresh) = read_saved(client, &permit).await else {
            return status("needs_review");
        };
        let outcome = if fresh.satisfies(id, &action) {
            "accepted"
        } else {
            "needs_review"
        };
        let view = fresh.projection();
        self.saved = Some(fresh);
        with_status(view, outcome)
    }

    pub(crate) fn prepare_asset(
        &self,
        client: &NativeClient,
        transport: &ProtocolTransport,
        asset: Asset,
    ) -> Result<PreparedLibraryAsset> {
        if asset.pack_icon {
            let pack = asset
                .pack
                .as_deref()
                .filter(|p| !p.is_empty() && p.len() <= 256)
                .ok_or_else(|| anyhow!("Pack icon unavailable"))?;
            ensure!(valid_product(pack), "Invalid pack");
            let url = self
                .pack_icons
                .get(pack)
                .or_else(|| self.added.icons.get(pack))
                .or_else(|| self.catalog.packs.icons.get(pack))
                .cloned()
                .ok_or_else(|| anyhow!("Pack icon unavailable"))?;
            validate_ios_sticker_url(&url)?;
            return Ok(PreparedLibraryAsset {
                client: client.clone(),
                transport: transport.clone(),
                kind: PreparedLibraryAssetKind::PackIcon { url },
            });
        }
        ensure!(valid_digest(&asset.id), "Invalid sticker identity");
        if let Some(pack) = asset.pack {
            let url = self
                .details
                .get(&pack)
                .and_then(|entries| entries.get(&asset.id))
                .cloned()
                .ok_or_else(|| anyhow!("Unknown pack item"))?;
            validate_ios_sticker_url(&url)?;
            return Ok(PreparedLibraryAsset {
                client: client.clone(),
                transport: transport.clone(),
                kind: PreparedLibraryAssetKind::PackItem { id: asset.id, url },
            });
        }
        let list = self
            .saved
            .as_ref()
            .ok_or_else(|| anyhow!("Saved list unavailable"))?;
        ensure!(list.order.contains(&asset.id), "Unknown Saved sticker");
        Ok(PreparedLibraryAsset {
            client: client.clone(),
            transport: transport.clone(),
            kind: PreparedLibraryAssetKind::Saved {
                id: asset.id.clone(),
                cached_source: list.urls.get(&asset.id).cloned(),
            },
        })
    }
}

pub(crate) struct PreparedLibraryAsset {
    client: NativeClient,
    transport: ProtocolTransport,
    kind: PreparedLibraryAssetKind,
}

enum PreparedLibraryAssetKind {
    PackIcon {
        url: String,
    },
    PackItem {
        id: String,
        url: String,
    },
    Saved {
        id: String,
        cached_source: Option<SavedStickerSource>,
    },
}

impl PreparedLibraryAsset {
    #[allow(dead_code)]
    pub(crate) async fn run(
        self,
        permit: impl Fn() -> bool + Send + Sync + 'static,
    ) -> Result<Vec<u8>> {
        self.run_traced(permit, None)
            .await
            .map_err(|err| anyhow!("{err}"))
    }

    pub(crate) async fn run_traced(
        self,
        permit: impl Fn() -> bool + Send + Sync + 'static,
        trace: Option<&stickers::ReadTrace>,
    ) -> Result<Vec<u8>, stickers::ReadError> {
        let lease = self
            .client
            .account_lease()
            .map_err(|_| stickers::ReadError::Cancelled)?;
        let permit = Arc::new(permit);
        let fence_permit = permit.clone();
        let fence: stickers::StickerReadFence = Arc::new(move || lease.current() && fence_permit());
        let current = || fence();
        if !current() {
            return Err(stickers::ReadError::Cancelled);
        }
        let client = self.client;
        let transport = self.transport;
        let kind = self.kind;
        let http = stickers::BoundedRead {
            inner: &*transport.http,
            exact_length: stickers::MAX_WIRE_DOWNLOAD,
        };
        stickers::with_legacy_http_scope(fence.clone(), true, async move {
            match kind {
                PreparedLibraryAssetKind::PackIcon { url } => {
                    let traced = stickers::TraceHttp {
                        inner: &http,
                        trace,
                        route: 4,
                    };
                    let media = stickers::fetch_http(
                        &url,
                        stickers::MAX_DOWNLOAD,
                        &traced,
                        &current,
                        false,
                    )
                    .await?;
                    if !current() {
                        return Err(stickers::ReadError::Cancelled);
                    }
                    if !stickers::valid_original(&media) {
                        if let Some(t) = trace {
                            t.result(
                                4,
                                stickers::TraceStage::Format,
                                stickers::TraceCause::Unsupported,
                            );
                        }
                        return Err(stickers::ReadError::Format);
                    }
                    Ok(media)
                }
                PreparedLibraryAssetKind::PackItem { id, url } => {
                    let traced = stickers::TraceHttp {
                        inner: &http,
                        trace,
                        route: 1,
                    };
                    stickers::PlainSticker::Saved {
                        url: &url,
                        id: &id,
                        compatibility_key: None,
                    }
                    .fetch(&traced, &current)
                    .await
                }
                PreparedLibraryAssetKind::Saved { id, cached_source } => {
                    let mut attempts = stickers::SourceAttempts::default();
                    let mut combined = stickers::ReadError::NoSource;
                    let mut fresh_source = None;
                    for refresh in [false, true] {
                        let source = if refresh {
                            match stickers::metadata(&client, std::slice::from_ref(&id), &current)
                                .await
                            {
                                Ok(rows) => {
                                    fresh_source =
                                        rows.first().and_then(SavedStickerSource::from_meta)
                                }
                                Err(stickers::ReadError::Cancelled) => {
                                    return Err(stickers::ReadError::Cancelled)
                                }
                                Err(err) => combined = combined.combine(err),
                            }
                            fresh_source.as_ref()
                        } else {
                            cached_source.as_ref()
                        };
                        let Some(source) = source else { continue };
                        match try_download_saved_source_traced(
                            source,
                            &id,
                            &http,
                            &current,
                            trace,
                            &mut attempts,
                        )
                        .await
                        {
                            Ok(media) => return Ok(media),
                            Err(stickers::ReadError::Cancelled) => {
                                return Err(stickers::ReadError::Cancelled)
                            }
                            Err(err) => combined = combined.combine(err),
                        }
                    }
                    if let Some(product_id) = fresh_source
                        .as_ref()
                        .and_then(|s| s.product_id.as_deref())
                        .or_else(|| cached_source.as_ref().and_then(|s| s.product_id.as_deref()))
                    {
                        if let Ok(Some(media)) = try_download_pack_fallback(
                            &client,
                            product_id,
                            &id,
                            &http,
                            &current,
                            trace,
                            &mut attempts,
                        )
                        .await
                        {
                            return Ok(media);
                        }
                    }
                    if !current() {
                        return Err(stickers::ReadError::Cancelled);
                    }
                    if attempts.integrity_failed {
                        return Err(stickers::ReadError::Integrity);
                    }
                    if combined == stickers::ReadError::NoSource {
                        if let Some(t) = trace {
                            t.result(
                                1,
                                stickers::TraceStage::Request,
                                stickers::TraceCause::NoSource,
                            );
                        }
                    }
                    Err(combined)
                }
            }
        })
        .await
    }
}

async fn try_download_pack_fallback(
    client: &NativeClient,
    product_id: &str,
    id: &str,
    http: &stickers::BoundedRead<'_>,
    permit: &impl Fn() -> bool,
    trace: Option<&stickers::ReadTrace>,
    attempts: &mut stickers::SourceAttempts,
) -> Result<Option<Vec<u8>>> {
    fresh(permit)?;
    let Ok(Ok(detail)) = tokio::time::timeout(
        Duration::from_secs(15),
        client.sticker_pack_detail(product_id),
    )
    .await
    else {
        return Ok(None);
    };
    fresh(permit)?;
    let Some(item) = detail.items.into_iter().find(|entry| entry.id == id) else {
        return Ok(None);
    };
    let pack_source = SavedStickerSource {
        original_url: (!item.original_url.trim().is_empty())
            .then(|| item.original_url.trim().to_owned())
            .filter(|u| validate_ios_sticker_url(u).is_ok()),
        thumbnail_url: (!item.thumbnail_url.trim().is_empty())
            .then(|| item.thumbnail_url.trim().to_owned())
            .filter(|u| validate_ios_sticker_url(u).is_ok()),
        ..Default::default()
    };
    Ok(
        try_download_saved_source_traced(&pack_source, id, http, permit, trace, attempts)
            .await
            .ok(),
    )
}

async fn try_download_saved_source_traced(
    source: &SavedStickerSource,
    id: &str,
    http: &stickers::BoundedRead<'_>,
    permit: &impl Fn() -> bool,
    trace: Option<&stickers::ReadTrace>,
    attempts: &mut stickers::SourceAttempts,
) -> Result<Vec<u8>, stickers::ReadError> {
    use stickers::ReadError;
    let mut failure = ReadError::NoSource;
    let aes_key = source.aes_key.as_deref();

    // The canonical original and encrypted copy have the same ID. WXGF
    // alternates can have their own digest. A preview never repairs a failed
    // identity check or gains the legacy HTTP capability.
    for (url, expected, key, route) in [
        (source.original_url.as_deref(), Some(id), aes_key, 1),
        (
            source
                .encrypted_url
                .as_deref()
                .filter(|_| aes_key.is_some()),
            Some(id),
            aes_key,
            2,
        ),
        (
            source.extern_url.as_deref(),
            source.extern_md5.as_deref(),
            aes_key,
            2,
        ),
        (source.thumbnail_url.as_deref(), None, aes_key, 4),
    ] {
        let Some(url) = url else { continue };
        if !permit() {
            return Err(ReadError::Cancelled);
        }
        if !attempts.admit(url, expected) {
            continue;
        }
        let traced = stickers::TraceHttp {
            inner: http,
            trace,
            route,
        };
        let fetched = async {
            if let Some(id) = expected.filter(|_| route == 1 || key.is_none()) {
                return stickers::PlainSticker::Saved {
                    url,
                    id,
                    compatibility_key: key,
                }
                .fetch(&traced, permit)
                .await;
            }
            let raw = stickers::fetch_http(
                url,
                stickers::MAX_WIRE_DOWNLOAD,
                &traced,
                permit,
                expected.is_some(),
            )
            .await?;
            stickers::decode_mobile_source(raw, key, expected, |bytes| {
                stickers::valid_original(&bytes).then_some(bytes)
            })
        }
        .await;
        if !permit() {
            return Err(ReadError::Cancelled);
        }
        match fetched {
            Ok(media) => return Ok(media),
            Err(ReadError::Cancelled) => return Err(ReadError::Cancelled),
            Err(error) => {
                if let Some(t) = trace {
                    match error {
                        ReadError::Format => t.result(
                            route,
                            stickers::TraceStage::Format,
                            stickers::TraceCause::Unsupported,
                        ),
                        ReadError::Integrity => t.result(
                            route,
                            stickers::TraceStage::Integrity,
                            stickers::TraceCause::Integrity,
                        ),
                        _ => {}
                    }
                }
                attempts.integrity_failed |= error == ReadError::Integrity;
                failure = failure.combine(error);
            }
        }
    }
    Err(failure)
}

fn with_status(mut payload: Value, outcome: &str) -> Value {
    payload["mutation"] = json!(outcome);
    payload
}

#[cfg(test)]
mod tests {
    use super::*;
    use wechat_protocol::custom_stickers::CustomStickerMetadata;
    const DIGEST: &str = "0123456789abcdef0123456789abcdef";
    const ANCHOR: &str = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

    fn saved_reply(
        id: &str,
        index: Option<u32>,
        token: &[u8],
        complete: bool,
    ) -> CustomStickerPage {
        let mut fields = vec![
            protobuf::bytes(1, &protobuf::uint(1, 0)),
            protobuf::bytes(3, id.as_bytes()),
        ];
        if let Some(index) = index {
            fields.push(protobuf::uint(2, u64::from(index)));
        }
        if !token.is_empty() {
            fields.push(protobuf::bytes(6, token));
        }
        if complete {
            fields.push(protobuf::uint(4, 1));
        }
        let reply = protobuf::message(&fields).unwrap();
        wechat_protocol::custom_stickers::decode_custom_stickers(&reply).unwrap()
    }

    #[test]
    fn saved_pagination_accepts_opaque_only_then_finishes_without_a_cursor() {
        let mut saved = Saved::default();
        let token = [0, 128, 255];
        assert_eq!(
            saved
                .take(saved_reply(ANCHOR, None, &token, false))
                .unwrap(),
            Some((0, token.to_vec()))
        );
        assert_eq!(
            saved.take(saved_reply(DIGEST, None, &[], true)).unwrap(),
            None
        );
        assert_eq!(saved.projection(), json!({"saved":[ANCHOR,DIGEST]}));
    }

    #[test]
    fn saved_pagination_keeps_explicit_index_and_rejects_missing_cursor() {
        for token in [&[][..], &[9][..]] {
            let mut saved = Saved::default();
            assert_eq!(
                saved
                    .take(saved_reply(ANCHOR, Some(7), token, false))
                    .unwrap(),
                Some((7, token.to_vec()))
            );
        }
        let error = Saved::default()
            .take(saved_reply(ANCHOR, None, &[], false))
            .unwrap_err();
        assert_eq!(error.to_string(), "Saved cursor unavailable");
    }

    fn row(id: &str, pack_type: u32, flags: u32, expiry: u32) -> StickerPackSummary {
        StickerPackSummary {
            id: id.into(),
            name: "Synthetic pack".into(),
            description: "a caption".into(),
            cover_url: "https://example.invalid/secret".into(),
            icon_url: "https://example.invalid/icon".into(),
            pack_type,
            flags,
            expiry,
            raw: b"private".to_vec(),
        }
    }

    #[test]
    fn restoring_requires_added_membership_not_free_catalog_eligibility() {
        let paid = row("paid.fixture", 4, 8, 1);
        let free = row("free.fixture", 4, 0, 0);
        assert!(!eligible(&paid, 2));
        assert!(eligible(&free, 2));
        let added = Packs {
            list: vec![paid, row(BUILTIN, 4, 0, 0)],
            icons: HashMap::new(),
        };
        assert!(require_added_pack(&added, "paid.fixture").is_ok());
        assert!(require_added_pack(&added, "free.fixture").is_err());
        assert!(require_added_pack(&added, BUILTIN).is_err());
        assert!(require_added_pack(&Packs::default(), "paid.fixture").is_err());
    }

    #[test]
    fn restoring_reads_exact_originals_and_only_builds_a_verified_bundle() {
        use std::sync::atomic::AtomicUsize;
        use wechat_protocol::transport::{HttpMethod, HttpRequest, HttpResponse, TransportFuture};
        struct Fixture {
            bytes: Vec<u8>,
            reads: AtomicUsize,
        }
        impl HttpTransport for Fixture {
            fn send<'a>(&'a self, req: HttpRequest) -> TransportFuture<'a, Result<HttpResponse>> {
                assert_eq!(req.method, HttpMethod::Get);
                assert!(req.body.is_empty());
                assert!(req.max_response_bytes <= stickers::MAX_DOWNLOAD);
                self.reads.fetch_add(1, Ordering::Relaxed);
                Box::pin(async {
                    Ok(HttpResponse {
                        status: 200,
                        headers: vec![],
                        body: self.bytes.clone(),
                    })
                })
            }
        }
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_time()
            .build()
            .unwrap();
        let bytes = stickers::builtin(0).unwrap().to_vec();
        let id = stickers::digest(&bytes);
        let http = Fixture {
            bytes,
            reads: AtomicUsize::new(0),
        };
        let mut detail = StickerPackDetail {
            summary: row("owned.fixture", 4, 8, 0),
            items: vec![wechat_protocol::sticker_packs::StickerPackItem {
                id: id.clone(),
                original_url: "https://wxapp.tc.qq.com/fixture-original".into(),
                thumbnail_url: "https://example.invalid/untrusted-thumb".into(),
                raw: vec![],
            }],
            raw: vec![],
        };
        assert!(rt
            .block_on(restore_pack_items(&detail, &http, &|| false))
            .is_err());
        assert_eq!(http.reads.load(Ordering::Relaxed), 0);
        let items = rt
            .block_on(restore_pack_items(&detail, &http, &|| true))
            .unwrap();
        assert_eq!(items[0].original, http.bytes);
        let wire = pack_archive::restored_bundle(
            "owner",
            &detail.summary.id,
            "550e8400-e29b-41d4-a716-446655440008",
            &items,
            &HashMap::new(),
        )
        .unwrap();
        let size = u32::from_le_bytes(wire[4..8].try_into().unwrap()) as usize;
        let value: Value = serde_json::from_slice(&wire[8..8 + size]).unwrap();
        assert_eq!(value["status"], "ready");
        assert_eq!(value["account"], "owner");
        assert_eq!(value["items"][0]["id"], id);
        assert_eq!(http.reads.load(Ordering::Relaxed), 1);
        detail.items[0].id = ANCHOR.into();
        assert!(rt
            .block_on(restore_pack_items(&detail, &http, &|| true))
            .is_err());
        assert_eq!(http.reads.load(Ordering::Relaxed), 2);
        detail.items[0].original_url = "https://example.invalid/wrong-host".into();
        assert!(rt
            .block_on(restore_pack_items(&detail, &http, &|| true))
            .is_err());
        assert_eq!(http.reads.load(Ordering::Relaxed), 2);
    }

    #[test]
    fn sticker_reconcile_hint_is_account_owned_and_not_a_chat_row() {
        let xml = "<sysmsg type='EmojiBackup'><EmojiBackup><OpCode>3</OpCode><DeviceID>00000000000000000000000000000000</DeviceID></EmojiBackup></sysmsg>";
        let decode = |from, to| {
            wechat_protocol::wire::decode_add_message(
                &crate::fixture_message_kind(from, to, xml, 91, 3, 10002),
                to,
            )
            .unwrap()
        };
        assert!(supported_sticker_control(&decode("weixin", "self"), "self"));
        assert!(!supported_sticker_control(&decode("peer", "self"), "self"));
        assert!(!supported_sticker_control(
            &decode("weixin", "self"),
            "other"
        ));
        let page = crate::project_batch(
            wechat_protocol::wire::SyncBatch {
                code: 0,
                flags: 0,
                cursor: vec![],
                continuation: false,
                commands: vec![wechat_protocol::wire::SyncCommand {
                    id: 5,
                    payload: decode("weixin", "self").raw,
                }],
            },
            "self",
        )
        .unwrap();
        let page: Value = serde_json::from_slice(&page).unwrap();
        assert_eq!(page["stickerLibraryChanged"], true);
        assert_eq!(page["messages"], json!([]));
        assert_eq!(page["deferred"].as_array().unwrap().len(), 1);
    }
    #[test]
    fn saved_order_binds_items_to_authenticated_ids_and_never_exports_urls() {
        let mut saved = Saved::default();
        let result = saved
            .take(CustomStickerPage {
                ids: vec![ANCHOR.into(), DIGEST.into()],
                metadata: vec![
                    CustomStickerMetadata {
                        id: DIGEST.into(),
                        original_url: Some("https://wxapp.tc.qq.com/secret".into()),
                        thumbnail_url: None,
                        raw: vec![5],
                    },
                    CustomStickerMetadata {
                        id: "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb".into(),
                        original_url: Some("https://wxapp.tc.qq.com/foreign".into()),
                        thumbnail_url: None,
                        raw: vec![],
                    },
                ],
                next_index: None,
                next_data: vec![],
                complete: true,
                version: Some("opaque".into()),
                raw: vec![],
            })
            .unwrap();
        assert!(result.is_none());
        assert!(saved.urls.contains_key(DIGEST) && saved.urls.len() == 1);
        assert_eq!(saved.projection(), json!({"saved":[ANCHOR,DIGEST]}));
        assert!(saved.matches_expected(None));
        assert!(saved.matches_expected(Some(&[ANCHOR.into(), DIGEST.into()])));
        assert!(!saved.matches_expected(Some(&[DIGEST.into(), ANCHOR.into()])));
        assert!(!saved.matches_expected(Some(&[DIGEST.into()])));
        assert!(saved.satisfies(
            DIGEST,
            &CustomStickerMutation::After {
                anchor: ANCHOR.into(),
                version: "opaque".into(),
                update_id: "one".into()
            }
        ));
        assert!(!saved.satisfies(DIGEST, &CustomStickerMutation::First));
        assert!(saved
            .take(CustomStickerPage {
                ids: vec![DIGEST.into()],
                metadata: vec![],
                next_index: None,
                next_data: vec![],
                complete: true,
                version: None,
                raw: vec![]
            })
            .is_err());
    }

    #[test]
    fn only_free_unexpired_packs_are_eligible_and_partial_lists_stay_marked() {
        let mut packs = Packs::default();
        let page = StickerPackPage {
            items: vec![
                row("free", 4, 0, 31),
                row("paid", 4, 8, 0),
                row("unknown", 0, 0, 0),
                row("expired", 4, 0, 30),
                row(BUILTIN, 4, 0, 0),
            ],
            next_cursor: vec![1],
            complete: false,
            restart: false,
            raw: vec![],
        };
        assert_eq!(packs.take(page).unwrap(), Some(vec![1]));
        let view = packs.projection(false, false, 30);
        assert_eq!(view["complete"], false);
        assert_eq!(view["packs"].as_array().unwrap().len(), 4);
        assert_eq!(view["packs"][0]["eligible"], true);
        for i in 1..=3 {
            assert_eq!(view["packs"][i]["eligible"], false);
        }
        assert!(!view.to_string().contains("secret"));
        assert!(packs
            .list
            .iter()
            .all(|item| item.raw.is_empty() && item.icon_url.is_empty()));
        assert!(packs
            .take(StickerPackPage {
                items: vec![],
                next_cursor: vec![],
                complete: false,
                restart: true,
                raw: vec![]
            })
            .is_err());
    }

    #[test]
    fn acknowledgement_cannot_be_fabricated_by_unparsed_data() {
        let ok = protobuf::bytes(1, &protobuf::int32(1, 0));
        let no = protobuf::bytes(1, &protobuf::int32(1, -1));
        assert_eq!(receipt(&Ok(ok)), "accepted");
        assert_eq!(receipt(&Ok(no)), "rejected");
        assert_eq!(receipt(&Ok(vec![255])), "needs_review");
        assert_eq!(receipt(&Err(anyhow!("unresolved"))), "needs_review");
    }

    #[test]
    fn saved_sources_use_strict_upstream_metadata_and_canonical_ids() {
        let mut row = CustomStickerMetadata {
            id: DIGEST.into(),
            original_url: Some("https://wxapp.tc.qq.com/original".into()),
            thumbnail_url: None,
            raw: [
                protobuf::bytes(5, b"https://wxapp.tc.qq.com/enc"),
                protobuf::bytes(6, b"0123456789abcdef0123456789abcdef"),
                protobuf::bytes(7, b"pack"),
                protobuf::bytes(8, b"https://wxapp.tc.qq.com/ext"),
                protobuf::bytes(9, b"ABCDEF0123456789ABCDEF0123456789"),
            ]
            .concat(),
        };
        let parsed = SavedStickerSource::from_meta(&row).unwrap();
        assert_eq!(
            parsed.extern_md5.as_deref(),
            Some("abcdef0123456789abcdef0123456789")
        );
        assert_eq!(parsed.product_id.as_deref(), Some("pack"));
        assert!(parsed.encrypted_url.is_some() && parsed.aes_key.is_some());
        row.raw.extend(protobuf::bytes(6, b"duplicate"));
        let invalid = SavedStickerSource::from_meta(&row).unwrap();
        assert!(invalid.encrypted_url.is_none() && invalid.aes_key.is_none());
        assert!(invalid.original_url.is_some());
        assert!(!valid_digest("ABCDEF0123456789ABCDEF0123456789"));
        assert!(!valid_product(" pack "));
    }

    #[test]
    fn saved_identity_failure_never_reloads_unverified_bytes_or_thumbnail() {
        use std::sync::atomic::AtomicUsize;
        use wechat_protocol::transport::{HttpRequest, HttpResponse, TransportFuture};
        struct OnlyOnce(AtomicUsize);
        impl HttpTransport for OnlyOnce {
            fn send<'a>(&'a self, _: HttpRequest) -> TransportFuture<'a, Result<HttpResponse>> {
                assert_eq!(self.0.fetch_add(1, Ordering::SeqCst), 0);
                Box::pin(async {
                    Ok(HttpResponse {
                        status: 200,
                        headers: vec![],
                        body: stickers::builtin(0).unwrap().to_vec(),
                    })
                })
            }
        }
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_time()
            .build()
            .unwrap();
        let source = SavedStickerSource {
            original_url: Some("https://wxapp.tc.qq.com/original".into()),
            aes_key: Some("11111111111111111111111111111111".into()),
            thumbnail_url: Some("https://wxapp.tc.qq.com/thumb".into()),
            ..Default::default()
        };
        let http = OnlyOnce(AtomicUsize::new(0));
        let bounded = stickers::BoundedRead {
            inner: &http,
            exact_length: stickers::MAX_WIRE_DOWNLOAD,
        };
        let mut attempts = stickers::SourceAttempts::default();
        assert_eq!(
            rt.block_on(try_download_saved_source_traced(
                &source,
                DIGEST,
                &bounded,
                &|| true,
                None,
                &mut attempts
            )),
            Err(stickers::ReadError::Integrity)
        );
        let refreshed = SavedStickerSource {
            thumbnail_url: Some("https://wxapp.tc.qq.com/thumb2".into()),
            ..source.clone()
        };
        assert_eq!(
            rt.block_on(try_download_saved_source_traced(
                &refreshed,
                DIGEST,
                &bounded,
                &|| true,
                None,
                &mut attempts
            )),
            Err(stickers::ReadError::NoSource)
        );
        assert_eq!(http.0.load(Ordering::SeqCst), 1);
        assert_eq!(
            rt.block_on(try_download_saved_source_traced(
                &source,
                DIGEST,
                &bounded,
                &|| false,
                None,
                &mut attempts
            )),
            Err(stickers::ReadError::Cancelled)
        );
    }

    #[test]
    fn saved_source_decrypts_encrypted_extern_wxgf_and_extracts_product_id() {
        use aes::cipher::{
            block_padding::Pkcs7, BlockEncrypt, BlockEncryptMut, KeyInit, KeyIvInit,
        };
        use wechat_protocol::transport::{HttpMethod, HttpRequest, HttpResponse, TransportFuture};

        let wxgf = include_bytes!("../../../../Fixtures/static.wxgf").to_vec();
        assert!(stickers::valid_original(&wxgf));

        let key = [0x11u8; 16];
        let aes_hex = "11111111111111111111111111111111";
        let digest = stickers::digest(&wxgf);
        let decoded = |data: &[u8]| {
            stickers::decode_mobile_source(data.to_vec(), Some(aes_hex), Some(&digest), |bytes| {
                stickers::valid_original(&bytes).then_some(bytes)
            })
            .ok()
        };

        // 1. AES-128-CBC (IV = key)
        type Aes128CbcEnc = cbc::Encryptor<aes::Aes128>;
        let enc_cbc = Aes128CbcEnc::new_from_slices(&key, &key)
            .unwrap()
            .encrypt_padded_vec_mut::<Pkcs7>(&wxgf);
        assert_eq!(decoded(&enc_cbc).as_deref(), Some(wxgf.as_slice()));

        // 2. AES-128-CBC (zero IV)
        let enc_zero = Aes128CbcEnc::new_from_slices(&key, &[0u8; 16])
            .unwrap()
            .encrypt_padded_vec_mut::<Pkcs7>(&wxgf);
        assert_eq!(decoded(&enc_zero).as_deref(), Some(wxgf.as_slice()));

        // 3. AES-128-ECB + PKCS7
        let cipher = aes::Aes128::new_from_slice(&key).unwrap();
        let pad = 16 - (wxgf.len() % 16);
        let mut enc_ecb = wxgf.clone();
        enc_ecb.resize(wxgf.len() + pad, pad as u8);
        for chunk in enc_ecb.as_chunks_mut::<16>().0 {
            cipher.encrypt_block(aes::Block::from_mut_slice(chunk));
        }
        assert_eq!(decoded(&enc_ecb).as_deref(), Some(wxgf.as_slice()));

        // 4. `SavedStickerSource::from_meta` preserves product_id even without direct URLs
        let raw_meta = protobuf::message(&[
            protobuf::bytes(1, DIGEST.as_bytes()),
            protobuf::bytes(7, b"com.example.pack"),
        ])
        .unwrap();
        let meta = CustomStickerMetadata {
            id: DIGEST.into(),
            original_url: None,
            thumbnail_url: None,
            raw: raw_meta,
        };
        let parsed = SavedStickerSource::from_meta(&meta).expect("product_id should admit source");
        assert_eq!(parsed.product_id.as_deref(), Some("com.example.pack"));

        // 5. End-to-end `try_download_saved_source_traced` with AES-CBC `extern_url`
        struct MockHttp(Vec<u8>);
        impl HttpTransport for MockHttp {
            fn send<'a>(&'a self, req: HttpRequest) -> TransportFuture<'a, Result<HttpResponse>> {
                assert_eq!(req.method, HttpMethod::Get);
                Box::pin(async {
                    Ok(HttpResponse {
                        status: 200,
                        headers: vec![],
                        body: self.0.clone(),
                    })
                })
            }
        }
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_time()
            .build()
            .unwrap();
        let mock = MockHttp(enc_cbc);
        let bounded = stickers::BoundedRead {
            inner: &mock,
            exact_length: stickers::MAX_WIRE_DOWNLOAD,
        };
        let src = SavedStickerSource {
            extern_url: Some("https://wxapp.tc.qq.com/251/20302/stodownload?enc=1".into()),
            aes_key: Some(aes_hex.into()),
            ..Default::default()
        };
        let downloaded = rt
            .block_on(try_download_saved_source_traced(
                &src,
                DIGEST,
                &bounded,
                &|| true,
                None,
                &mut stickers::SourceAttempts::default(),
            ))
            .unwrap();
        assert_eq!(downloaded, wxgf);
        let legacy = SavedStickerSource {
            original_url: src.extern_url.clone(),
            extern_url: None,
            ..src
        };
        for (id, expected) in [
            (digest.as_str(), Ok(wxgf.clone())),
            (DIGEST, Err(stickers::ReadError::Integrity)),
        ] {
            let result = rt.block_on(try_download_saved_source_traced(
                &legacy,
                id,
                &bounded,
                &|| true,
                None,
                &mut stickers::SourceAttempts::default(),
            ));
            assert_eq!(result, expected);
        }
    }
}
