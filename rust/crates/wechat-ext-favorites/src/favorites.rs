//! Read-only favorite synchronization and detail decoding. The caller owns
//! the inventory and must commit each cursor only with all of its changes.
use anyhow::{bail, ensure, Result};
use std::collections::{BTreeMap, BTreeSet};
use wechat_protocol::protobuf as p;

use wechat_protocol::favorites as upstream;
const MAX_KEY: usize = 8192;
/// Maximum identifiers per read-only detail request.
pub const BATCH_LIMIT: usize = 20;
const MAX_CHANGES: usize = 1024;

#[path = "favorites_mutation.rs"]
mod mutation;
pub(crate) use mutation::{additive_tags, valid_batch_tag_additions};
pub use mutation::{
    exact_batch_tags, favorite_web_address, FavoriteTagBatchStatus, Write, BATCH_DELETE_LIMIT,
    BATCH_TAG_LIMIT,
};

#[path = "favorites_note.rs"]
mod note;
pub(crate) use note::favorite_pdf_bytes;
pub use note::{
    valid_favorite_pdf_name, FavoriteDirectChatMediaSource, FavoriteNoteLocation, MixedNoteBlock,
    MixedNoteDocument, MixedNoteIdentity, MixedNoteMediaFormat, MixedNoteMediaKind,
    MixedNoteMediaRef, MixedNoteOriginalUpload, MixedNoteThumbnailUpload, NoteDocumentUpload,
    NoteRegistration, TextNoteDocument, UploadedFavoriteChatMedia, UploadedMixedNote,
    UploadedMixedNoteAttachment, UploadedTextNote,
};

#[path = "favorites_note_revision.rs"]
pub(crate) mod note_revision;
pub use note_revision::{FavoriteNoteLayoutAsset, FavoriteNoteReplacement, FavoriteNoteRevision};

#[path = "favorite_upload_profile.rs"]
pub(crate) mod upload_profile;
pub use upload_profile::FavoriteUploadProfile;

#[path = "favorite_storage_packet.rs"]
mod storage_packet;
pub use storage_packet::{
    prepare_favorite_storage_media, prepare_favorite_storage_pdf, FavoriteStorageDocumentPacket,
    FavoriteStorageOriginalUpload, FavoriteStorageThumbnailUpload,
};

#[path = "favorite_safe_route.rs"]
pub(crate) mod safe_route;
pub use safe_route::{FavoriteHtmlRouteCheck, FavoriteReadRoute, FavoriteSafeRoute};

#[path = "favorite_stream_integrity.rs"]
mod stream_integrity;
pub use stream_integrity::FavoriteStreamIntegrity;

/// Server-announced favorite metadata, including explicit tombstones.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Change {
    pub id: u32,
    pub kind: i32,
    pub sequence: u32,
    pub updated: u32,
    pub deleted: bool,
}

/// One selector-1 response. The key is opaque; never mix it with message or tag sync.
#[derive(PartialEq, Eq)]
pub struct Page {
    pub next_key: Vec<u8>,
    pub more: bool,
    pub changes: Vec<Change>,
}

/// One requested payload, including its version for reconciliation.
pub struct Detail {
    pub id: u32,
    pub sequence: u32,
    pub updated: u32,
    pub deleted: bool,
    pub content: Vec<u8>,
}

fn opt_u32(fields: &[p::Field], number: u32) -> Result<Option<u32>> {
    match p::optional(fields, number)? {
        Some(p::Value::Varint(n)) => Ok(Some(u32::try_from(*n)?)),
        None => Ok(None),
        _ => bail!("Invalid favorite scalar"),
    }
}

fn i32_field(fields: &[p::Field], number: u32) -> Result<i32> {
    let n = p::scalar(fields, number)?;
    let v = n as i32;
    ensure!(n == v as i64 as u64, "Invalid signed favorite field");
    Ok(v)
}

// Only advance the iOS cursor when the whole upstream page can be committed.
pub(crate) fn project_page(page: upstream::FavoriteSyncPage, key: &[u8]) -> Result<Page> {
    ensure!(
        key.len() <= MAX_KEY && page.items.len() <= MAX_CHANGES,
        "Favorite page too large"
    );
    ensure!(
        page.tags.is_empty() && page.skipped.is_empty(),
        "Unsupported favorite command"
    );
    let more = page.continues();
    let next_key = if page.stores_key() {
        ensure!(
            !page.next_key.is_empty() && page.next_key != key && page.next_key.len() <= MAX_KEY,
            "Favorite sync cursor did not advance"
        );
        page.next_key
    } else {
        key.to_vec()
    };
    let mut changes = BTreeMap::<u32, Change>::new();
    for item in page.items {
        let id = item.id;
        let deleted = item.flag & 1 != 0;
        ensure!(
            id != 0 && (deleted || item.kind > 0),
            "Invalid favorite change"
        );
        let change = Change {
            id,
            kind: item.kind,
            sequence: item.update_seq,
            updated: item.update_time,
            deleted,
        };
        match changes.get(&id) {
            Some(old) if old.sequence > change.sequence => {}
            Some(old) if old.sequence == change.sequence => {
                ensure!(old == &change, "Conflicting favorite revisions")
            }
            _ => {
                changes.insert(id, change);
            }
        }
    }
    Ok(Page {
        next_key,
        more,
        changes: changes.into_values().collect(),
    })
}

pub(crate) fn project_batch(batch: upstream::FavoriteBatch, ids: &[u32]) -> Result<Vec<Detail>> {
    ensure!(
        batch.skipped.is_empty() && batch.missing.is_empty() && batch.objects.len() == ids.len(),
        "Incomplete favorite detail page"
    );
    let mut wanted: BTreeSet<_> = ids.iter().copied().collect();
    ensure!(
        !wanted.contains(&0) && wanted.len() == ids.len(),
        "Invalid favorite identifiers"
    );
    batch
        .objects
        .into_iter()
        .map(|item| {
            ensure!(wanted.remove(&item.id), "Unexpected favorite detail");
            wechat_ext_rpc::ExtensionServiceRejected::check(
                wechat_ext_rpc::ExtensionService::Favorites,
                item.status,
            )?;
            ensure!(
                item.xml.len() <= 2 * 1024 * 1024,
                "Favorite detail too large"
            );
            Ok(Detail {
                id: item.id,
                sequence: item.update_seq,
                updated: item.update_time,
                deleted: item.deleted(),
                content: item.xml.into_bytes(),
            })
        })
        .collect()
}

pub(crate) fn registration_readback_response(
    batch: upstream::FavoriteBatch,
    id: u32,
) -> Result<Option<Detail>> {
    // Only an explicit empty successful reply permits a second read. Never repeat the add.
    if batch.missing == [id] && batch.objects.is_empty() && batch.skipped.is_empty() {
        let f = p::decode(&batch.raw)?;
        let base = p::decode(p::data(&f, 1)?)?;
        if f.len() == 2
            && base.len() == 1
            && i32_field(&base, 1)? == 0
            && opt_u32(&f, 2)? == Some(0)
        {
            return Ok(None);
        }
    }
    Ok(project_batch(batch, &[id])?.pop())
}

#[cfg(test)]
mod tests {
    use super::*;
    fn page() -> upstream::FavoriteSyncPage {
        upstream::FavoriteSyncPage {
            items: vec![upstream::FavoriteItemChange {
                id: 42,
                kind: 1,
                flag: 1,
                update_time: 50,
                update_seq: 3,
            }],
            next_key: vec![7],
            more: true,
            tags: vec![],
            skipped: vec![],
            raw: vec![],
        }
    }
    #[test]
    fn favorites_cursor_commands_and_stale_pages() {
        let first = project_page(page(), &[]).unwrap();
        assert_eq!(first.next_key, [7]);
        assert!(first.more);
        assert_eq!(
            first.changes,
            [Change {
                id: 42,
                kind: 1,
                sequence: 3,
                updated: 50,
                deleted: true
            }]
        );
        assert!(project_page(page(), &[7]).is_err());
        let mut last = page();
        last.items.clear();
        let final_page = project_page(last, &[6]).unwrap();
        assert_eq!(final_page.next_key, [6]);
        assert!(!final_page.more);
    }
    #[test]
    fn favorites_conflicting_revision_or_skipped_stream_fails_closed() {
        let mut input = page();
        let mut conflict = input.items[0].clone();
        conflict.flag = 0;
        input.items.push(conflict);
        assert!(project_page(input, &[]).is_err());
        let mut wrong = page();
        wrong.tags.push(upstream::FavoriteTagChange {
            id: 1,
            name: "tag".into(),
            deleted: false,
            seq: 1,
        });
        assert!(project_page(wrong, &[]).is_err());
    }
    #[test]
    fn favorites_detail_reply_reconciles_exact_ids() {
        let mut batch = upstream::FavoriteBatch {
            objects: vec![upstream::FavoriteObject {
                id: 42,
                status: 0,
                xml: "xml".into(),
                flag: 0,
                update_time: 50,
                update_seq: 3,
                edit_count: 0,
            }],
            skipped: vec![],
            missing: vec![],
            raw: vec![],
        };
        let result = project_batch(batch.clone(), &[42]).unwrap();
        assert_eq!(
            (result[0].id, result[0].sequence, result[0].updated),
            (42, 3, 50)
        );
        assert_eq!(result[0].content, b"xml");
        assert!(project_batch(batch.clone(), &[43]).is_err());
        batch.missing.push(42);
        assert!(project_batch(batch, &[42]).is_err());
    }
}
