//! Opaque references into a freshly authenticated Favorites detail. The app
//! never supplies a CDN location, key, file type or authentication material.
use super::{
    content::{document, leaf, one},
    *,
};
use anyhow::{ensure, Context};
use fav::{FavoriteDownloadDescriptor as Descriptor, FavoriteDownloadKind as Kind};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use wechat_protocol::{favorites as fav, ChannelsPost};

#[derive(Clone, serde::Deserialize, serde::Serialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Selection {
    pub id: u32,
    pub sequence: u32,
    pub revision: String,
    pub index: usize,
    pub thumbnail: bool,
}

pub(crate) fn failure(error: &anyhow::Error) -> &'static str {
    if let Some(rejection) = wechat_protocol::ServiceRejected::find(error) {
        if rejection.service == wechat_protocol::Service::CdnDownload {
            let code = i64::from(rejection.code);
            if fav::is_favorite_media_expired_code(code) {
                return "favorite_expired";
            }
            if fav::is_favorite_media_retryable_code(code) {
                return "favorite_temporary";
            }
        }
    }
    "media_unavailable"
}

pub(crate) enum Source {
    Storage(Descriptor),
    Channels(ChannelsPost),
    Cover(Vec<String>),
}

struct Asset {
    view: Value,
    original: Option<Source>,
    thumbnail: Option<Source>,
}

pub(crate) fn revision(detail: &Detail) -> String {
    hex::encode(Sha256::digest(&detail.content))
}

fn descriptor(
    node: roxmltree::Node<'_, '_>,
    id: &str,
    kind: Kind,
    thumb: bool,
) -> Option<Descriptor> {
    // Do not downgrade conflicting integrity metadata to an unverified copy.
    let fields: &[&[&str]] = if thumb {
        &[
            &["thumbfullsize", "thumbsize"],
            &["thumbfullmd5"],
            &["cdn_thumburl", "cdnthumburl"],
            &["cdn_thumbkey", "cdnthumbkey"],
        ]
    } else {
        &[
            &["fullsize", "datasize"],
            &["fullmd5"],
            &["cdn_dataurl", "cdndataurl"],
            &["cdn_datakey", "cdndatakey"],
        ]
    };
    for aliases in fields {
        let mut matching = node
            .children()
            .filter(|n| n.is_element() && aliases.contains(&n.tag_name().name()));
        if let Some(first) = matching.next() {
            if matching.next().is_some() || leaf(node, first.tag_name().name())?.trim().is_empty() {
                return None;
            }
        }
    }
    let attr = |names: &[&str]| -> Option<String> {
        names
            .iter()
            .find_map(|name| leaf(node, name))
            .map(|s| s.trim().to_owned())
    };
    let (file, key, size, md5) = if thumb {
        (
            attr(&["cdn_thumburl", "cdnthumburl"]),
            attr(&["cdn_thumbkey", "cdnthumbkey"]),
            attr(&["thumbfullsize", "thumbsize"]),
            attr(&["thumbfullmd5"]),
        )
    } else {
        (
            attr(&["cdn_dataurl", "cdndataurl"]),
            attr(&["cdn_datakey", "cdndatakey"]),
            attr(&["fullsize", "datasize"]),
            attr(&["fullmd5"]),
        )
    };
    let expected_bytes = size.map(|v| v.parse::<u64>()).transpose().ok()?;
    let digest = md5.as_deref().unwrap_or_default();
    let file_key = if kind == Kind::NoteBody {
        fav::favorite_note_body_file_key(
            id,
            digest,
            leaf(node, "datafmt").is_some_and(|s| s.eq_ignore_ascii_case("md")),
        )
    } else {
        fav::favorite_file_key(id, digest, thumb)
    };
    let descriptor = Descriptor {
        file_id: file?,
        aes_key: hex::decode(key?).ok()?,
        file_key,
        kind,
        thumbnail: thumb,
        expected_bytes,
        expected_md5: md5.map(|s| s.to_ascii_lowercase()),
    };
    descriptor.validate().ok()?;
    Some(descriptor)
}

fn channels(node: roxmltree::Node<'_, '_>) -> Option<Asset> {
    let mut feeds = node.children().filter(|n| {
        n.is_element()
            && matches!(
                n.tag_name().name(),
                "finderFeed" | "finderMegaVideo" | "finderLive" | "finderLiveInvite"
            )
    });
    let feed = feeds.next()?;
    if feeds.next().is_some() || feed.tag_name().namespace().is_some() {
        return None;
    }
    // Favorites and chat have the same strict single-video finderFeed grammar.
    let post = wechat_ext_compat::channels_ext::from_video_feed(feed);
    let mut sources = crate::message_projection::cover_sources(feed);
    if sources.is_empty() {
        sources.extend(["coverUrl", "thumbUrl"].iter().filter_map(|name| {
            let url = wechat_protocol::media::validate_link_thumbnail_url(leaf(feed, name)?.trim())
                .ok()?;
            (url.scheme() == "https").then(|| url.to_string())
        }));
    }
    let title = ["desc", "nickname"]
        .iter()
        .find_map(|key| leaf(feed, key).filter(|s| !s.trim().is_empty()))
        .unwrap_or("视频号");
    let thumb = (!sources.is_empty()).then_some(Source::Cover(sources));
    Some(Asset {
        view: json!({"kind":if post.is_some(){"channels"}else{"cover"},"title":super::clean(title,256),
                     "thumbnail":thumb.is_some()}),
        original: post.map(Source::Channels),
        thumbnail: thumb,
    })
}

fn catalog(detail: &Detail) -> Option<Vec<Asset>> {
    if detail.deleted || detail.id == 0 || detail.sequence == 0 {
        return None;
    }
    let doc = document(&detail.content)?;
    let root = doc.root_element();
    let ty = root.attribute("type")?.parse::<u32>().ok()?;
    if !matches!(ty, 2 | 4 | 8 | 16 | 18 | 20) {
        return None;
    }
    if ty == 20 {
        if let Some(asset) = channels(root) {
            return Some(vec![asset]);
        }
    }
    let list = one(root, "datalist")?;
    let rows: Vec<_> = list
        .children()
        .filter(|n| n.has_tag_name("dataitem"))
        .take(257)
        .collect();
    if rows.len() > 256 {
        return None;
    }
    if ty == 20 {
        if rows.len() == 1 && matches!(rows[0].attribute("datatype"), Some("22" | "23" | "25")) {
            return channels(rows[0]).map(|v| vec![v]);
        }
        return None;
    }
    let mut found = HashSet::new();
    let mut assets = Vec::new();
    for row in rows {
        let (kind, label) = match row.attribute("datatype") {
            Some("2") => (Kind::Image, "image"),
            Some("4") => (Kind::Video, "video"),
            Some("15") => (Kind::Sight, "video"),
            Some("8") if ty == 18 && row.attribute("htmlid") == Some(fav::NOTE_BODY_HTML_ID) => {
                (Kind::NoteBody, "body")
            }
            Some("8") => (Kind::File, "file"),
            _ => continue,
        };
        let id = row.attribute("dataid")?.trim();
        if id.is_empty() || id.len() > 256 || !found.insert(id) {
            return None;
        }
        let Some(source) = descriptor(row, id, kind, false) else {
            continue;
        };
        let thumbnail = matches!(kind, Kind::Image | Kind::Video | Kind::Sight)
            .then(|| descriptor(row, id, kind, true))
            .flatten();
        let title = leaf(row, "datatitle")
            .map(str::trim)
            .filter(|s| crate::attachments::valid_name(s))
            .unwrap_or_default();
        let format = leaf(row, "datafmt")
            .unwrap_or_default()
            .trim()
            .trim_start_matches('.');
        let anchor = row
            .attribute("htmlid")
            .filter(|s| !s.is_empty() && s.len() <= 256)
            .map(|s| hex::encode(Sha256::digest(s.as_bytes())));
        let ext = (format.len() <= 12 && format.bytes().all(|v| v.is_ascii_alphanumeric()))
            .then(|| format.to_ascii_lowercase());
        let view = json!({"kind":label,"title":title,"format":ext,
                          "size":source.expected_bytes,"thumbnail":thumbnail.is_some(),"anchor":anchor});
        assets.push(Asset {
            original: Some(Source::Storage(source)),
            thumbnail: thumbnail.map(Source::Storage),
            view,
        });
    }
    Some(assets)
}

/// Only the current account's complete native notes may enter the standard
/// Moments note builder. Translate the storage aliases, never copy local
/// paths, source descriptors, arbitrary XML, or tags into the audience card.
pub(crate) fn post_note(
    detail: &Detail,
    owner: &str,
) -> Option<wechat_protocol::moments::PostNote> {
    use wechat_protocol::moments as up;
    if detail.deleted || detail.id == 0 || detail.sequence == 0 {
        return None;
    }
    let xml = std::str::from_utf8(&detail.content).ok()?;
    let stored = fav::parse_favorite_note(xml).ok()?;
    if owner.is_empty()
        || stored.own_username != owner
        || stored.body_items != 1
        || stored.text_items > 1
        || stored.unsupported_media_items != 0
        || stored.media_items != stored.media.len()
    {
        return None;
    }
    let doc = document(&detail.content)?;
    let list = one(doc.root_element(), "datalist")?;
    let mut items = Vec::new();
    let mut abstract_text = String::new();
    let mut seen = HashSet::new();
    let mut bodies = 0;
    for row in list.children().filter(|n| n.is_element()) {
        if !row.has_tag_name("dataitem") || items.len() >= up::MAX_NOTE_ITEMS {
            return None;
        }
        let ty: i32 = row.attribute("datatype")?.parse().ok()?;
        let mut item = up::PostNoteItem::new(ty);
        item.data_id = row.attribute("dataid")?.to_owned();
        if item.data_id.is_empty() || !seen.insert(item.data_id.clone()) {
            return None;
        }
        item.data_source_id = row.attribute("datasourceid").unwrap_or_default().into();
        item.html_id = row.attribute("htmlid").unwrap_or_default().into();
        let kind = match ty {
            1 => {
                abstract_text = super::clean(leaf(row, "datadesc")?, 128);
                None
            }
            2 => Some(Kind::Image),
            4 => Some(Kind::Video),
            8 if item.html_id == fav::NOTE_BODY_HTML_ID => {
                bodies += 1;
                Some(Kind::NoteBody)
            }
            8 => Some(Kind::File),
            _ => return None,
        };
        if let Some(kind) = kind {
            descriptor(row, &item.data_id, kind, false)?;
        }
        let mut emitted = HashSet::new();
        for child in row.children().filter(|n| n.is_element()) {
            let field = match child.tag_name().name() {
                "cdn_dataurl" => "cdndataurl",
                "cdn_datakey" => "cdndatakey",
                "cdn_thumburl" => "cdnthumburl",
                "cdn_thumbkey" => "cdnthumbkey",
                "thumbfullsize" => "thumbsize",
                "fullsize" => "datasize",
                key @ ("datafmt" | "cdndataurl" | "cdndatakey" | "cdnthumburl" | "cdnthumbkey"
                | "datatitle" | "datadesc" | "datasize" | "thumbsize" | "duration"
                | "fullmd5" | "head256md5" | "thumbfullmd5" | "thumbhead256md5"
                | "cdnencryver" | "filetype" | "thumbfiletype") => key,
                _ => continue,
            };
            if !up::NOTE_ITEM_FIELDS.contains(&field) || !emitted.insert(field) {
                return None;
            }
            let value = leaf(row, child.tag_name().name())?;
            item.fields.push((field.into(), value.into()));
        }
        items.push(item);
    }
    if bodies != 1 || items.len() != 1 + stored.text_items + stored.media_items {
        return None;
    }
    let title = [
        super::clean(&stored.title, 128),
        abstract_text,
        "收藏笔记".into(),
    ]
    .into_iter()
    .find(|s| !s.is_empty())?;
    let mut note = up::PostNote::new(title, u64::from(detail.id), items);
    note.author = owner.to_owned();
    note.edit_user = owner.to_owned();
    note.edit_time = i64::from(detail.updated);
    let post = up::PostObject::new(
        owner.to_owned(),
        detail.updated.max(1),
        String::new(),
        up::PostContent::Note(note.clone()),
    );
    up::post_timeline_object(&post, &up::PostVisibility::OnlyMe).ok()?;
    Some(note)
}

pub(super) fn list_metadata(detail: &Detail, kind: i32) -> Option<Value> {
    if !matches!(kind, 2 | 4 | 6 | 8 | 16 | 18 | 20) || detail.deleted || detail.sequence == 0 {
        return None;
    }
    let (thumbnail, caption) = if kind == 6 {
        let pin = super::notes::location_view(detail)?;
        (
            None,
            ["name", "address"]
                .iter()
                .find_map(|k| pin[*k].as_str().filter(|v| !v.is_empty()))
                .unwrap_or_default()
                .to_owned(),
        )
    } else {
        let assets = catalog(detail)?;
        let thumb = assets.iter().position(|item| item.thumbnail.is_some());
        let title = assets
            .iter()
            .filter(|a| a.view["kind"] != "body")
            .find_map(|a| a.view["title"].as_str().filter(|v| !v.is_empty()))
            .unwrap_or_default();
        let caption = if kind == 18 {
            let doc = document(&detail.content)?;
            let list = one(doc.root_element(), "datalist")?;
            let summary = list
                .children()
                .filter(|n| n.has_tag_name("dataitem") && n.attribute("datatype") == Some("1"))
                .find_map(|row| leaf(row, "datadesc"));
            super::clean(summary.unwrap_or(title), 512)
        } else {
            super::clean(title, 512)
        };
        (thumb, caption)
    };
    if thumbnail.is_none() && caption.is_empty() {
        return None;
    }
    Some(
        json!({"revision":revision(detail),"thumbnail":thumbnail,"caption":super::clean(&caption,512)}),
    )
}

pub(super) fn detail_view(detail: &Detail, link: Option<String>, account: &str) -> Value {
    let mut result = json!({"link":link});
    if let Some(location) = super::notes::location_view(detail) {
        result["location"] = location;
        return result;
    }
    let Some(items) = catalog(detail) else {
        return result;
    };
    let stored = std::str::from_utf8(&detail.content)
        .ok()
        .and_then(|v| fav::parse_favorite_note(v).ok());
    let editable = stored.as_ref().is_some_and(|note| {
        note.own_username == account
            && note.is_editable()
            && note.version < u32::MAX
            && items.iter().filter(|a| a.view["kind"] == "body").count() == 1
    });
    let projections = items
        .into_iter()
        .enumerate()
        .map(|(i, item)| {
            let mut view = item.view;
            view["index"] = json!(i);
            view
        })
        .collect::<Vec<_>>();
    result["assets"] = json!(projections);
    result["revision"] = json!(revision(detail));
    result["editableNote"] = json!(editable);
    if let Some(note) = stored.and_then(|_| post_note(detail, account)) {
        result["shareableNote"] = json!(true);
        result["noteTitle"] = json!(note.title);
    }
    result
}

fn select(detail: &Detail, selected: &Selection) -> anyhow::Result<Source> {
    ensure!(
        !detail.deleted
            && detail.id == selected.id
            && detail.sequence == selected.sequence
            && selected.revision == revision(detail),
        "favorite changed"
    );
    let item = catalog(detail)
        .and_then(|v| v.into_iter().nth(selected.index))
        .context("missing favorite object")?;
    if selected.thumbnail {
        item.thumbnail.context("missing thumbnail")
    } else {
        item.original.context("no original")
    }
}

impl NativeSession {
    pub(crate) async fn favorite_asset(
        &self,
        selection: &Selection,
        current: impl Fn() -> bool + Send + Clone + 'static,
    ) -> anyhow::Result<Source> {
        ensure!(
            selection.id > 0
                && selection.index < 256
                && selection.sequence != 0
                && selection.revision.len() == 64
                && current(),
            "favorite scope"
        );
        let detail = self
            .fresh_favorite(selection.id, current.clone())
            .await
            .map_err(|e| anyhow::anyhow!("favorite read {e:?}"))?;
        ensure!(current(), "favorite revoked");
        select(&detail, selection)
    }

    pub(crate) async fn download_favorite_asset(
        &self,
        expected: &str,
        selection: Selection,
        file: std::fs::File,
        progress: Arc<AtomicU64>,
        covers: &crate::native_transport::ChannelsCoverHttp,
        current: impl Fn() -> bool + Send + Sync + Clone + 'static,
    ) -> anyhow::Result<Value> {
        ensure!(
            expected == self.expected_account && current(),
            "wrong favorite owner"
        );
        let lease = self.client.account_lease()?;
        let current = move || current() && lease.current();
        let source = match self.favorite_asset(&selection, current.clone()).await? {
            Source::Storage(source) => source,
            Source::Cover(sources) => {
                use wechat_protocol::media::AsyncDownloadSink;
                ensure!(selection.thumbnail, "not a video");
                let mut sink = crate::attachment_sink::AttachmentSink::new(file, 4 * 1024 * 1024)?;
                let image = Self::verified_channel_cover(sources, covers, current.clone())
                    .await
                    .map_err(|_| anyhow::anyhow!("cover unavailable"))?;
                ensure!(current(), "favorite revoked");
                sink.write_all(&image).await?;
                sink.finish_received(image.len() as u64).await?;
                return Ok(
                    json!({"byteCount":image.len(),"sha256":hex::encode(Sha256::digest(&image))}),
                );
            }
            Source::Channels(post) => {
                let mut sink = crate::attachment_sink::AttachmentSink::new(
                    file,
                    crate::channels_playback::MAX_BYTES as u64,
                )?;
                let fence = || {
                    ensure!(current(), "favorite revoked");
                    Ok(())
                };
                let (length, sha) = self
                    .download_channels_post(post, &mut sink, fence, progress)
                    .await
                    .map_err(|_| anyhow::anyhow!("favorite video unavailable"))?;
                ensure!(current(), "favorite revoked");
                return Ok(json!({"byteCount":length,"sha256":sha}));
            }
        };
        let limit = match source.kind {
            _ if source.thumbnail => 4 * 1024 * 1024u64,
            Kind::NoteBody => 2 * 1024 * 1024,
            Kind::Image => wechat_protocol::media::MAX_NATIVE_UPLOAD_BYTES as u64,
            _ => fav::NOTE_FILE_SIZE_LIMIT,
        };
        ensure!(
            source.expected_bytes.is_none_or(|n| n <= limit),
            "favorite too large"
        );
        let mut sink = crate::attachment_sink::AttachmentSink::new(
            file,
            source.expected_bytes.unwrap_or(limit),
        )?;
        let config = self
            .client
            .cdn_config_guarded(|| {
                ensure!(current(), "favorite revoked");
                Ok(())
            })
            .await?;
        let cdn = self.bind_cdn(config, std::time::Duration::from_secs(30))?;
        let receipt = cdn
            .download_favorite_to_with_progress_async(
                &source,
                cdn.http.as_ref(),
                self.transport.clock.as_ref(),
                |pos, _| {
                    ensure!(current() && pos <= limit + 16, "favorite revoked");
                    progress.store(pos, Ordering::Release);
                    Ok(())
                },
                &mut sink,
            )
            .await?;
        ensure!(
            current()
                && receipt.byte_length > 0
                && source
                    .expected_bytes
                    .is_none_or(|n| n == receipt.byte_length)
                && source
                    .expected_md5
                    .as_ref()
                    .is_none_or(|md5| md5.eq_ignore_ascii_case(&receipt.md5)),
            "invalid favorite receipt"
        );
        sink.finish_received(receipt.byte_length).await?;
        ensure!(current(), "favorite revoked");
        Ok(json!({"byteCount":receipt.byte_length,"sha256":receipt.sha256}))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn favorite_assets_classify_only_typed_cdn_rejections() {
        use wechat_protocol::{Service, ServiceRejected};
        let error = |service, code| {
            anyhow::Error::from(ServiceRejected::new(service, code)).context("stream")
        };
        assert_eq!(
            failure(&error(Service::CdnDownload, -5103059)),
            "favorite_expired"
        );
        assert_eq!(
            failure(&error(Service::CdnDownload, -5103011)),
            "favorite_temporary"
        );
        assert_eq!(
            failure(&error(Service::Favorites, -5103059)),
            "media_unavailable"
        );
        assert_eq!(
            failure(&anyhow::anyhow!("untrusted -5103059")),
            "media_unavailable"
        );
    }

    #[test]
    fn favorite_cover_uses_upstream_single_video_grammar_and_redacted_metadata() {
        let feed = r#"<finderFeed><objectId>1234</objectId><objectNonceId>123456_0_1</objectNonceId><desc>sample</desc><feedType>4</feedType><mediaCount>1</mediaCount><mediaList><media><mediaType>4</mediaType><coverUrl>https://example.invalid/never-share</coverUrl></media></mediaList></finderFeed>"#;
        let detail = Detail { id:7, sequence:9, updated:1, deleted:false,
            content:format!(r#"<favitem type="20"><datalist><dataitem datatype="22">{feed}</dataitem></datalist></favitem>"#).into_bytes() };
        let view = detail_view(&detail, None, "owner");
        assert_eq!(view["assets"][0]["kind"], "channels");
        let preview = list_metadata(&detail, 20).unwrap();
        assert_eq!(preview["caption"], "sample");
        assert_eq!(preview["thumbnail"], 0);
        assert!(!preview.to_string().contains("never-share"));
        assert!(!view.to_string().contains("123456_0_1"));
        let mut selection = Selection {
            id: 7,
            sequence: 9,
            revision: revision(&detail),
            index: 0,
            thumbnail: true,
        };
        assert!(matches!(select(&detail, &selection), Ok(Source::Cover(_))));
        selection.thumbnail = false;
        assert!(matches!(
            select(&detail, &selection),
            Ok(Source::Channels(_))
        ));
    }

    fn sample() -> Detail {
        Detail { id: 7, sequence: 9, updated: 1, deleted: false,
            content: br#"<favitem type="18"><datalist><dataitem datatype="8" htmlid="WeNoteHtmlFile" dataid="f1"><datafmt>htm</datafmt><cdn_dataurl>private-file</cdn_dataurl><cdn_datakey>0123456789abcdef0123456789abcdef</cdn_datakey><fullsize>42</fullsize></dataitem><dataitem datatype="2" dataid="f2"><cdn_dataurl>second-file</cdn_dataurl><cdn_datakey>0123456789abcdef0123456789abcdef</cdn_datakey><cdn_thumburl>thumb</cdn_thumburl><cdn_thumbkey>1123456789abcdef0123456789abcdef</cdn_thumbkey></dataitem></datalist></favitem>"#.to_vec() }
    }
    #[test]
    fn favorite_assets_check_revision_and_do_not_expose_storage_material() {
        let mut detail = sample();
        let projection = detail_view(&detail, None, "owner");
        assert_eq!(projection["assets"][0]["kind"], "body");
        assert_eq!(projection["assets"][1]["thumbnail"], true);
        assert!(!projection.to_string().contains("private-file"));
        assert!(!projection.to_string().contains("01234567"));
        let mut ref_ = Selection {
            id: 7,
            sequence: 9,
            revision: revision(&detail),
            index: 0,
            thumbnail: true,
        };
        assert!(select(&detail, &ref_).is_err());
        ref_.index = 1;
        assert!(matches!(select(&detail, &ref_), Ok(Source::Storage(ref d)) if d.thumbnail));
        detail.sequence += 1;
        assert!(select(&detail, &ref_).is_err());
        detail.sequence -= 1;
        detail.content.push(b' ');
        assert!(select(&detail, &ref_).is_err());
        detail.deleted = true;
        assert!(catalog(&detail).is_none());
    }
}
