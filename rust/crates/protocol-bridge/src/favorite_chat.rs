//! Bind a reviewed chat card to its live message and owner. Only the app's
//! existing verified original download can supply the corresponding upload.
use super::super::content::{document, leaf, one};
use super::*;
use crate::attachments::DownloadPlan;
use fav::{FavoriteChatItem, FavoriteMessageContent as Content, FavoriteMessageSource as Source};

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Selection {
    peer: String,
    outgoing: bool,
    sender: Option<String>,
    server_id: u64,
    content: Card,
}

#[derive(Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case", deny_unknown_fields)]
enum Card {
    Location {
        latitude: f64,
        longitude: f64,
        scale: i32,
        name: String,
        address: String,
        poi: String,
    },
    Visual {
        packet: String,
        original: bool,
        upload: Box<Block>,
    },
}

impl Selection {
    pub(super) fn validate(&self, count: usize) -> anyhow::Result<()> {
        ensure!(
            self.server_id > 0 && !self.peer.is_empty(),
            "missing source"
        );
        match &self.content {
            Card::Location {
                latitude,
                longitude,
                scale,
                name,
                address,
                poi,
            } => {
                ensure!(
                    count == 0
                        && (-90.0..=90.0).contains(latitude)
                        && (-180.0..=180.0).contains(longitude)
                        && (0..=30).contains(scale)
                        && name.len() <= 4096
                        && address.len() <= 4096
                        && poi.len() <= 1024
                        && [name, address, poi]
                            .iter()
                            .all(|v| !v.chars().any(char::is_control)),
                    "invalid location"
                );
            }
            Card::Visual {
                packet,
                original,
                upload,
            } => {
                ensure!(
                    !packet.is_empty() && packet.len() <= 128 * 1024,
                    "invalid message"
                );
                validate_blocks(std::slice::from_ref(upload.as_ref()), count, false)?;
                ensure!(
                    matches!(
                        upload.as_ref(),
                        Block::Upload {
                            media: MediaKind::Video,
                            ..
                        }
                    ) || (*original
                        && matches!(
                            upload.as_ref(),
                            Block::Upload {
                                media: MediaKind::Image,
                                ..
                            }
                        )),
                    "unsupported source"
                );
            }
        }
        Ok(())
    }

    fn source(&self, owner: &str) -> anyhow::Result<Source> {
        message_source(
            &self.peer,
            self.sender.as_deref(),
            self.outgoing,
            self.server_id,
            owner,
        )
    }
}

fn message_source(
    peer: &str,
    sender: Option<&str>,
    outgoing: bool,
    server_id: u64,
    owner: &str,
) -> anyhow::Result<Source> {
    ensure!(server_id > 0, "missing server ID");
    let group = crate::group_management::valid_room(peer);
    ensure!(
        group
            || crate::contact_remark::valid_peer(peer, owner)
            || super::super::super::directory_actions::enterprise(peer),
        "unavailable chat"
    );
    ensure!(
        !owner.is_empty() && !owner.eq_ignore_ascii_case(peer),
        "wrong owner"
    );
    let sender = match (sender, group, outgoing) {
        (Some(member), true, false)
            if crate::text_send::member_identity(member) && member != owner =>
        {
            member.to_owned()
        }
        (None, true, true) => owner.to_owned(),
        (None, false, _) => String::new(),
        _ => anyhow::bail!("wrong sender"),
    };
    let (from, to) = if outgoing {
        (owner.to_owned(), peer.to_owned())
    } else {
        (peer.to_owned(), owner.to_owned())
    };
    Ok(Source {
        from_user: from,
        to_user: to,
        real_sender: sender,
        server_id,
        own_username: owner.to_owned(),
    })
}

fn verified_plan(
    packet: &str,
    source: &Source,
    media: MediaKind,
    original: bool,
) -> anyhow::Result<DownloadPlan> {
    let bytes = STANDARD.decode(packet)?;
    let owner = source.own_username.as_str();
    let msg = wire::decode_add_message(&bytes, owner)?;
    let id = source.server_id.to_string();
    ensure!(
        msg.peer == source.talker()
            && msg.from == source.from_user
            && msg.to == source.to_user
            && msg.server_message_id.as_deref() == Some(id.as_str())
            && msg.outgoing == (source.from_user == owner),
        "stale selection"
    );
    if crate::group_management::valid_room(&msg.peer) && !msg.outgoing {
        ensure!(
            crate::message_projection::group_sender(&msg, owner)
                == Some(source.real_sender.as_str()),
            "stale group sender"
        );
    }
    match (media, msg.message_type) {
        (MediaKind::Image, 3) if original => pictures::original_plan(&bytes, owner, &msg.peer, &id),
        (MediaKind::Video, 43 | 62) => videos::plan_for(
            &bytes,
            owner,
            &msg.peer,
            &id,
            if original {
                videos::CopyKind::Original
            } else {
                videos::CopyKind::Standard
            },
        ),
        _ => None,
    }
    .context("missing original")
}

pub(crate) fn location_view(detail: &Detail) -> Option<Value> {
    if detail.deleted || detail.id == 0 || detail.sequence == 0 {
        return None;
    }
    let doc = document(&detail.content)?;
    let root = doc.root_element();
    if root.attribute("type") != Some("6") {
        return None;
    }
    let pin = one(root, "locitem")?;
    let lat = leaf(pin, "lat")?.parse::<f64>().ok()?;
    let lng = leaf(pin, "lng")?.parse::<f64>().ok()?;
    if !(-90.0..=90.0).contains(&lat) || !(-180.0..=180.0).contains(&lng) {
        return None;
    }
    Some(json!({"latitude":lat,"longitude":lng,
        "name":super::super::clean(leaf(pin,"poiname").unwrap_or(""),256),
        "address":super::super::clean(leaf(pin,"label").unwrap_or(""),1024)}))
}

fn same_source(root: roxmltree::Node<'_, '_>, source: &Source, item_type: u32) -> bool {
    let Some(src) = one(root, "source") else {
        return false;
    };
    root.attribute("type") == Some(item_type.to_string().as_str())
        && src.attribute("sourceid") == Some(source.source_id().as_str())
        && leaf(src, "msgid") == Some(source.server_id.to_string().as_str())
        && leaf(src, "fromusr") == Some(source.chat_names().0)
        && leaf(src, "tousr") == Some(source.to_user.as_str())
        && leaf(src, "realchatname").unwrap_or_default() == source.chat_names().1
        && src.attribute("sourcetype") == Some(source.source_type().code().to_string().as_str())
}

/// An explicitly reviewed refresh of a known chat favorite. This shape
/// carries neither upload material nor a fallback add operation.
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Touch {
    peer: String,
    sender: Option<String>,
    outgoing: bool,
    server_id: u64,
    item_type: u32,
    revision: String,
}

impl Touch {
    pub(crate) fn matches(&self, detail: &Detail, owner: &str, id: u32, sequence: u32) -> bool {
        if detail.deleted
            || id == 0
            || detail.id != id
            || sequence == 0
            || detail.sequence != sequence
            || !matches!(self.item_type, 2 | 4 | 6)
            || !hex_token(&self.revision, 64)
            || assets::revision(detail) != self.revision
        {
            return false;
        }
        let Ok(source) = message_source(
            &self.peer,
            self.sender.as_deref(),
            self.outgoing,
            self.server_id,
            owner,
        ) else {
            return false;
        };
        document(&detail.content)
            .is_some_and(|doc| same_source(doc.root_element(), &source, self.item_type))
    }
}

pub(crate) fn matches_chat(detail: &Detail, item: &FavoriteChatItem) -> bool {
    if detail.deleted || detail.sequence == 0 || detail.id == 0 {
        return false;
    }
    let Some(doc) = document(&detail.content) else {
        return false;
    };
    let root = doc.root_element();
    let Some(src) = one(root, "source") else {
        return false;
    };
    let source = &item.source;
    if !same_source(root, source, item.item_type())
        || leaf(src, "createtime").and_then(|value| value.parse::<u32>().ok())
            != Some(item.created_at)
    {
        return false;
    }
    match &item.content {
        Content::Location(expected) => {
            let Some(loc) = one(root, "locitem") else {
                return false;
            };
            leaf(loc, "lat").and_then(|v| v.parse().ok()) == Some(expected.latitude)
                && leaf(loc, "lng").and_then(|v| v.parse().ok()) == Some(expected.longitude)
                && leaf(loc, "label").unwrap_or_default() == expected.label
                && leaf(loc, "poiname").unwrap_or_default() == expected.poi_name
                && leaf(loc, "poiid").unwrap_or_default() == expected.poi_id
                && leaf(loc, "scale").and_then(|s| s.parse::<i32>().ok()) == Some(expected.scale)
        }
        Content::Image(_) | Content::Video(_) => {
            let Some(asset) = one(root, "datalist").and_then(|n| one(n, "dataitem")) else {
                return false;
            };
            // Upstream understands the canonical stored fields. Refuse
            // duplicates rather than allowing any parser to pick one of two
            // conflicting sizes, locators, keys or digests.
            let mut fields = std::collections::HashSet::new();
            if asset.attribute("datatype") != Some(item.item_type().to_string().as_str())
                || asset.attribute("datasourceid") != Some(source.source_id().as_str())
                || asset.children().filter(|n| n.is_element()).any(|n| {
                    n.tag_name().namespace().is_some()
                        || !fields.insert(n.tag_name().name())
                        || n.children().any(|child| !child.is_text())
                        || n.children().count() > 1
                })
            {
                return false;
            }
            std::str::from_utf8(&detail.content)
                .ok()
                .and_then(fav::stored_favorite_media)
                .is_some_and(|saved| {
                    saved.created_at == item.created_at && saved.content == item.content
                })
        }
        _ => false,
    }
}

impl NativeSession {
    pub(super) async fn save_chat_favorite(
        &self,
        operation: String,
        selection: Selection,
        files: Vec<File>,
        submitted: &AtomicBool,
        current: impl Fn() -> bool + Clone + Send + Sync + 'static,
    ) -> anyhow::Result<ResultState> {
        let source = selection.source(&self.expected_account)?;
        let (client_id, created_at) =
            super::super::source_id(&operation).map_err(|_| anyhow::anyhow!("clock"))?;
        let content = match selection.content {
            Card::Location {
                latitude,
                longitude,
                scale,
                name,
                address,
                poi,
            } => Content::Location(fav::FavoriteLocationContent {
                latitude,
                longitude,
                scale,
                label: address,
                poi_name: name,
                poi_id: poi,
            }),
            Card::Visual {
                packet,
                original,
                upload,
            } => {
                let Block::Upload {
                    media,
                    title: _,
                    format,
                    duration,
                    file,
                    thumb,
                } = *upload
                else {
                    anyhow::bail!("bad upload")
                };
                let original_plan = verified_plan(&packet, &source, media, original)?;
                let data_id = fresh_id(u64::from(created_at) * 1000)?;
                let mut files = VecDeque::from(files);
                let pending =
                    prepare_upload(&mut files, media, &data_id, file, thumb, current.clone())
                        .await?;
                let first = pending.first().context("missing source")?;
                let expected_md5 = match &original_plan {
                    DownloadPlan::Cdn(d) => d.expected_md5.as_deref(),
                    DownloadPlan::Tp(d) => d.expected_md5.as_deref(),
                };
                ensure!(
                    files.is_empty()
                        && pending.len() == 2
                        && original_plan
                            .expected_bytes()
                            .is_none_or(|n| n == u64::from(first.digest.size))
                        && expected_md5
                            .is_none_or(|v| v.eq_ignore_ascii_case(&first.digest.full_md5)),
                    "not the reviewed original"
                );
                let uploaded = self
                    .upload_favorite_files(
                        source.source_type().code(),
                        &source.source_id(),
                        pending,
                        current.clone(),
                    )
                    .await?;
                let mut payload = fav::FavoriteMediaContent {
                    data_id,
                    format,
                    duration,
                    ..Default::default()
                };
                for (id, thumb, file) in uploaded {
                    ensure!(id == payload.data_id, "unexpected receipt");
                    if thumb {
                        payload.thumb = Some(file)
                    } else {
                        payload.data = Some(file)
                    }
                }
                ensure!(
                    payload.thumb.is_some() && payload.data.is_some(),
                    "missing receipt"
                );
                if media == MediaKind::Image {
                    payload.duration = 0;
                    Content::Image(payload)
                } else {
                    // The official video item stores duration, not datafmt.
                    payload.format.clear();
                    Content::Video(payload)
                }
            }
        };
        let item = FavoriteChatItem {
            source,
            content,
            created_at,
        };
        let add = fav::FavoriteAddRequest {
            client_id,
            item_type: item.item_type(),
            source_type: item.source.source_type().code(),
            source_id: item.source.source_id(),
            xml: item.xml()?,
        };
        let reply = self
            .rpc
            .run_guarded(
                || {
                    ensure!(
                        current() && !submitted.swap(true, Ordering::AcqRel),
                        "revoked or duplicate selection"
                    );
                    Ok(())
                },
                |client| async move { client.favorites_add(&add).await },
            )
            .await?;
        if reply.ret != 0 {
            return Ok(ResultState::Rejected);
        }
        let id = reply.id;
        if !reply.applied() || !reply.failed_file_ids.is_empty() {
            return Ok(ResultState::Unknown((id != 0).then_some(id)));
        }
        if let Ok(mut pending) = self.favorite_save_readback.lock() {
            *pending = Some(PendingFavoriteReadback {
                operation,
                owner: self.expected_account.clone(),
                id,
                declaration: FavoriteWitness::Chat(Box::new(item.clone())),
                acknowledged_at: Instant::now(),
            });
        }
        Ok(match self.fresh_favorite(id, current.clone()).await {
            Ok(detail) if current() && matches_chat(&detail, &item) => ResultState::Accepted(id),
            _ => ResultState::Unknown(Some(id)),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn chat_favorite_media_uses_typed_readback_and_rejects_changed_keys_and_sender() {
        let file = |id: &str| fav::FavoriteCdnFile {
            url: id.into(),
            key: "fake-key".into(),
            digest: fav::FavoriteFileDigest {
                size: 10,
                head256md5: "head".into(),
                full_md5: "whole".into(),
            },
        };
        for image in [true, false] {
            let media = fav::FavoriteMediaContent {
                data_id: "a".repeat(32),
                format: if image { "jpg".into() } else { String::new() },
                duration: if image { 0 } else { 42 },
                data: Some(file("photo-id")),
                thumb: Some(file("thumb-id")),
            };
            let item = FavoriteChatItem {
                source: Source {
                    from_user: "group@chatroom".into(),
                    to_user: "owner".into(),
                    real_sender: "sender".into(),
                    server_id: 78,
                    own_username: "owner".into(),
                },
                created_at: 123,
                content: if image {
                    Content::Image(media)
                } else {
                    Content::Video(media)
                },
            };
            let xml = item.xml().unwrap();
            let check = |data: String| {
                matches_chat(
                    &Detail {
                        id: 11,
                        sequence: 7,
                        updated: 124,
                        deleted: false,
                        content: data.into_bytes(),
                    },
                    &item,
                )
            };
            assert!(check(xml.clone()));
            for (from, to) in [
                ("fake-key", "not-the-key"),
                ("thumb-id", "other-thumbnail"),
                ("sender", "someone"),
                ("</fullmd5>", "</fullmd5><fullmd5>other</fullmd5>"),
                ("<createtime>123", "<createtime>124"),
            ] {
                assert!(!check(xml.replace(from, to)), "{from}");
            }
        }
    }

    #[test]
    fn chat_favorite_checks_source_owner_and_location_readback() {
        let mut selection = Selection {
            peer: "peer".into(),
            sender: None,
            outgoing: false,
            server_id: 77,
            content: Card::Location {
                latitude: 12.345,
                longitude: -87.65,
                scale: 14,
                name: "A".into(),
                address: "road".into(),
                poi: "".into(),
            },
        };
        assert!(selection.validate(0).is_ok());
        assert!(selection.validate(1).is_err());
        assert!(selection.source("peer").is_err());
        let source = selection.source("owner").unwrap();
        assert!(verified_plan("AAAA", &source, MediaKind::Image, true).is_err());
        let item = FavoriteChatItem {
            source,
            created_at: 10,
            content: Content::Location(fav::FavoriteLocationContent {
                latitude: 12.345,
                longitude: -87.65,
                scale: 14,
                poi_name: "A".into(),
                label: "road".into(),
                poi_id: "".into(),
            }),
        };
        let mut detail = Detail {
            id: 4,
            sequence: 5,
            deleted: false,
            updated: 11,
            content: item.xml().unwrap().into_bytes(),
        };
        assert!(matches_chat(&detail, &item));
        let mut touch = Touch {
            peer: "peer".into(),
            sender: None,
            outgoing: false,
            server_id: 77,
            item_type: 6,
            revision: assets::revision(&detail),
        };
        assert!(touch.matches(&detail, "owner", 4, 5));
        assert!(!touch.matches(&detail, "another", 4, 5));
        assert!(!touch.matches(&detail, "owner", 4, 6));
        assert!(!touch.matches(&detail, "owner", 5, 5));
        touch.server_id = 99;
        assert!(!touch.matches(&detail, "owner", 4, 5));
        touch.server_id = 77;
        assert_eq!(location_view(&detail).unwrap()["name"], "A");
        detail.content = String::from_utf8(detail.content)
            .unwrap()
            .replace("12.345", "11.345")
            .into_bytes();
        assert!(!matches_chat(&detail, &item));
        assert!(!touch.matches(&detail, "owner", 4, 5));
        selection.peer = "room@chatroom".into();
        assert!(selection.source("owner").is_err());
        selection.sender = Some("friend".into());
        assert!(selection.source("owner").is_ok());
    }
}
