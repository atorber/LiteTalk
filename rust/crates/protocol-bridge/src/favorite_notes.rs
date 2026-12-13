//! iOS file-descriptor and foreground lease adapter. All Favorites XML,
//! versions, storage encryption, quick-upload checks and conflict copies use
//! the public protocol models; no file path or CDN credential crosses FFI.
use super::{assets, *};
use anyhow::{ensure, Context};
use serde::Deserialize;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::{
    collections::{HashMap, VecDeque},
    fs::File,
    os::unix::fs::{FileExt, MetadataExt},
    time::{Duration, Instant},
};
use wechat_protocol::favorites::{
    self as fav, FavoriteNoteMediaKind as MediaKind, FavoriteNotePart as Part,
    FavoriteRichNoteEdit as Edit, FavoriteRichNoteItem as Item,
};

#[path = "favorite_chat.rs"]
mod chat;
pub(super) use chat::{location_view, matches_chat, Touch};

#[derive(Clone, Debug, Eq, PartialEq, serde::Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Version {
    pub id: u32,
    pub sequence: u32,
    pub revision: String,
}

pub(super) fn hex_token(token: &str, len: usize) -> bool {
    token.len() == len
        && token
            .bytes()
            .all(|b| b.is_ascii_digit() || matches!(b, b'a'..=b'f'))
}

impl Version {
    pub(crate) fn valid(&self) -> bool {
        self.id > 0 && self.sequence > 0 && hex_token(&self.revision, 64)
    }
    pub(crate) fn matches(&self, detail: &Detail) -> bool {
        self.valid()
            && !detail.deleted
            && detail.id == self.id
            && self.sequence == detail.sequence
            && self.revision == assets::revision(detail)
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Request {
    pub account: String,
    pub generation: u64,
    pub operation: String,
    plan: Plan,
}

#[derive(Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case", deny_unknown_fields)]
enum Plan {
    Chat {
        selection: chat::Selection,
    },
    Create {
        blocks: Vec<Block>,
    },
    Edit {
        version: Version,
        blocks: Vec<Block>,
    },
    Copy {
        conflict: String,
        year: i32,
        month: u32,
        day: u32,
    },
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Frozen {
    size: u64,
    sha256: String,
}

#[derive(Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case", deny_unknown_fields)]
enum Block {
    Text {
        text: String,
    },
    Keep {
        anchor: String,
    },
    Upload {
        media: MediaKind,
        title: String,
        format: String,
        duration: u32,
        file: Frozen,
        thumb: Option<Frozen>,
    },
}

impl Plan {
    fn validate(&self, count: usize) -> anyhow::Result<()> {
        let blocks = match self {
            Plan::Chat { selection } => return selection.validate(count),
            Plan::Copy {
                conflict,
                year,
                month,
                day,
            } => {
                ensure!(
                    count == 0 && hex_token(conflict, 32) && (2000..=9999).contains(year),
                    "invalid conflict"
                );
                fav::favorite_note_conflict_title("", *year, *month, *day)?;
                return Ok(());
            }
            Plan::Edit { version, blocks } => {
                ensure!(
                    version.valid() && version.sequence < u32::MAX,
                    "invalid note revision"
                );
                blocks
            }
            Plan::Create { blocks } => blocks,
        };
        validate_blocks(blocks, count, matches!(self, Plan::Edit { .. }))
    }
}

fn validate_blocks(blocks: &[Block], count: usize, editing: bool) -> anyhow::Result<()> {
    ensure!(
        (1..=2 * fav::NOTE_MEDIA_LIMIT + 1).contains(&blocks.len()),
        "too many blocks"
    );
    let (mut media_count, mut descriptors, mut chars, mut total) = (0, 0, 0, 0u64);
    let mut seen = HashSet::new();
    let mut nonempty = false;
    for block in blocks {
        match block {
            Block::Text { text } => {
                chars += text.chars().count();
                ensure!(
                    chars <= fav::NOTE_TEXT_LIMIT
                        && !text
                            .chars()
                            .any(|c| c.is_control() && !matches!(c, '\n' | '\t' | '\r'))
                        && text
                            .split(['\r', '\n'])
                            .all(|l| l.chars().count() <= fav::NOTE_LINE_LIMIT),
                    "invalid note text"
                );
                nonempty |= !text.trim().is_empty();
            }
            Block::Keep { anchor } => {
                ensure!(
                    editing && hex_token(anchor, 64) && seen.insert(anchor),
                    "bad note reference"
                );
                media_count += 1;
            }
            Block::Upload {
                media,
                title,
                format,
                duration,
                file,
                thumb,
            } => {
                ensure!(
                    crate::attachments::valid_name(title)
                        && format.len() <= 12
                        && format.bytes().all(|c| c.is_ascii_alphanumeric())
                        && (*media == MediaKind::File || !format.is_empty())
                        && (*media == MediaKind::Video && (1..=86400).contains(duration)
                            || *media != MediaKind::Video && *duration == 0)
                        && (*media == MediaKind::File) == thumb.is_none(),
                    "invalid attachment metadata"
                );
                ensure!(
                    (1..=fav::NOTE_FILE_SIZE_LIMIT).contains(&file.size)
                        && hex_token(&file.sha256, 64),
                    "bad attachment"
                );
                if let Some(thumb) = thumb {
                    ensure!(
                        (1..=512 * 1024).contains(&thumb.size) && hex_token(&thumb.sha256, 64),
                        "invalid thumbnail"
                    );
                    descriptors += 1;
                }
                media_count += 1;
                descriptors += 1;
                total += file.size;
            }
        }
    }
    ensure!(
        media_count <= fav::NOTE_MEDIA_LIMIT
            && descriptors == count
            && total <= 512 * 1024 * 1024
            && (nonempty || media_count > 0),
        "invalid note selection"
    );
    Ok(())
}

struct PendingFile {
    data_id: String,
    thumbnail: bool,
    file_type: fav::FavoriteFileType,
    digest: fav::FavoriteFileDigest,
    source: Input,
}

enum Input {
    Body(Vec<u8>),
    File(File),
}

impl PendingFile {
    fn check(&self, source_type: u32, source_id: &str) -> fav::FavoriteFastUploadCheck {
        fav::FavoriteFastUploadCheck {
            data_id: format!("{}{}", self.data_id, u8::from(self.thumbnail)),
            digest: self.digest.clone(),
            source_type,
            source_id: source_id.to_owned(),
        }
    }

    fn prepare(self) -> anyhow::Result<fav::PreparedFavoriteSource> {
        let key = fav::favorite_file_key(&self.data_id, &self.digest.full_md5, self.thumbnail);
        match self.source {
            Input::Body(bytes) => {
                fav::PreparedFavoriteSource::from_bytes(&bytes, self.file_type, &key)
            }
            Input::File(file) => {
                fav::PreparedFavoriteSource::from_file(file, self.digest, self.file_type, &key)
            }
        }
    }
}

fn random() -> anyhow::Result<u32> {
    Ok(u32::from_ne_bytes(wechat_protocol::crypto::random::<4>()?))
}

fn fresh_id(ms: u64) -> anyhow::Result<String> {
    Ok(fav::favorite_data_id(ms, random()?))
}

fn verify_frozen(
    file: &File,
    frozen: &Frozen,
    media: MediaKind,
    thumb: bool,
    current: &impl Fn() -> bool,
) -> anyhow::Result<()> {
    let meta = file.metadata()?;
    ensure!(
        meta.is_file()
            && meta.nlink() == 1
            && meta.mode() & 0o077 == 0
            && meta.len() == frozen.size,
        "not a private staged file"
    );
    let mut hash = Sha256::new();
    let mut offset = 0;
    let mut chunk = vec![0; 256 * 1024];
    while offset < frozen.size {
        ensure!(current(), "note cancelled");
        let n = (frozen.size - offset).min(chunk.len() as u64) as usize;
        file.read_exact_at(&mut chunk[..n], offset)?;
        if offset == 0 {
            if thumb {
                ensure!(chunk[..n].starts_with(&[0xff, 0xd8, 0xff]), "not JPEG");
            } else if media == MediaKind::Image {
                ensure!(
                    matches!(
                        image::guess_format(&chunk[..n])?,
                        image::ImageFormat::Jpeg
                            | image::ImageFormat::Png
                            | image::ImageFormat::Gif
                            | image::ImageFormat::WebP
                    ),
                    "unsupported note image"
                );
            } else if media == MediaKind::Video {
                ensure!(n >= 12 && &chunk[4..8] == b"ftyp", "unsupported note video");
            }
        }
        hash.update(&chunk[..n]);
        offset += n as u64;
    }
    ensure!(
        hex::encode(hash.finalize()) == frozen.sha256 && file.metadata()?.len() == meta.len(),
        "changed file"
    );
    Ok(())
}

async fn prepare_upload(
    files: &mut VecDeque<File>,
    media: MediaKind,
    data_id: &str,
    file: Frozen,
    thumb: Option<Frozen>,
    current: impl Fn() -> bool + Send + Clone + 'static,
) -> anyhow::Result<Vec<PendingFile>> {
    let mut pending = Vec::new();
    for (thumbnail, frozen) in std::iter::once(file).chain(thumb).enumerate() {
        let fd = files.pop_front().context("missing attachment")?;
        let watch = current.clone();
        let len = frozen.size;
        let thumbnail = thumbnail == 1;
        let fd = tokio::task::spawn_blocking(move || -> anyhow::Result<File> {
            verify_frozen(&fd, &frozen, media, thumbnail, &watch)?;
            Ok(fd)
        })
        .await??;
        let source = wechat_protocol::media::FileUploadSource::new(fd.try_clone()?, len)?;
        let digest = fav::FavoriteFileDigest::from_source(&source, len).await?;
        pending.push(PendingFile {
            data_id: data_id.to_owned(),
            thumbnail,
            file_type: media.file_type(),
            digest,
            source: Input::File(fd),
        });
    }
    Ok(pending)
}

async fn prepare_edit(
    stored: Option<&fav::FavoriteStoredNote>,
    account: &str,
    device_id: &str,
    now: u64,
    blocks: Vec<Block>,
    files: Vec<File>,
    current: impl Fn() -> bool + Send + Clone + 'static,
) -> anyhow::Result<(Edit, Vec<PendingFile>)> {
    let mut files = VecDeque::from(files);
    let mut existing = HashMap::new();
    let mut used = Vec::new();
    if let Some(note) = stored {
        ensure!(
            note.is_editable() && note.own_username == account && note.version < u32::MAX,
            "read only note"
        );
        for media in &note.media {
            let hash = hex::encode(Sha256::digest(media.html_id.as_bytes()));
            ensure!(
                existing.insert(hash, media).is_none(),
                "duplicate note anchor"
            );
            used.push(media.html_id.clone());
        }
    }
    let mut parts = Vec::with_capacity(blocks.len());
    let mut pending = Vec::new();
    for block in blocks {
        ensure!(current(), "note cancelled");
        match block {
            Block::Text { text } => parts.push(Part::Text(text)),
            Block::Keep { anchor } => {
                let mut kept = existing
                    .remove(&anchor)
                    .context("stale attachment")?
                    .clone();
                kept.carried_over = true;
                parts.push(Part::Media(Box::new(kept)));
            }
            Block::Upload {
                media,
                title,
                format,
                duration,
                file,
                thumb,
            } => {
                let html_id = fav::next_favorite_note_html_id(used.iter().map(String::as_str));
                used.push(html_id.clone());
                let data_id = fresh_id(now)?;
                let desc = fav::favorite_note_size_desc(file.size);
                pending.extend(
                    prepare_upload(&mut files, media, &data_id, file, thumb, current.clone())
                        .await?,
                );
                parts.push(Part::Media(Box::new(fav::FavoriteNoteMediaItem {
                    kind: media,
                    data_id,
                    html_id,
                    data_source_id: String::new(),
                    format,
                    title,
                    desc,
                    duration,
                    data: None,
                    thumb: None,
                    carried_over: false,
                })));
            }
        }
    }
    ensure!(files.is_empty(), "extra note descriptor");
    let body_id = fresh_id(now)?;
    let text_id = fresh_id(now)?;
    let edit = match stored {
        Some(note) => note.edit_parts(parts, device_id, &body_id, &text_id)?,
        None => Edit {
            item: Item {
                parts,
                own_username: account.to_owned(),
                device_id: device_id.to_owned(),
                source_id: fav::favorite_note_source_id(now, random()?),
                created_at: u32::try_from(now / 1000)?,
                version: 1,
                body_data_id: body_id.clone(),
                body: None,
                text_data_id: text_id,
            },
            tags: vec![],
            tag_ids: vec![],
        },
    };
    let body = edit.item.html()?.into_bytes();
    ensure!(
        !body.is_empty() && body.len() <= 2 * 1024 * 1024,
        "invalid note body"
    );
    pending.push(PendingFile {
        data_id: body_id,
        thumbnail: false,
        file_type: fav::FavoriteFileType::Image,
        digest: fav::favorite_note_body_digest(&body)?,
        source: Input::Body(body),
    });
    Ok((edit, pending))
}

pub(crate) struct Conflict {
    note_id: u32,
    operation: String,
    edit: Edit,
    at: Instant,
}

enum ResultState {
    Accepted(u32),
    Rejected,
    Conflict,
    Unknown(Option<u32>),
    Unsent,
}

fn clear_note_conflict(slot: &mut Option<Conflict>, account: &str, id: u32) {
    if slot
        .as_ref()
        .is_some_and(|entry| entry.note_id == id && entry.edit.item.own_username == account)
    {
        *slot = None;
    }
}

pub(super) fn matches_note(detail: &Detail, item: &Item) -> bool {
    let Some(body) = &item.body else { return false };
    if detail.deleted || detail.sequence == 0 {
        return false;
    }
    std::str::from_utf8(&detail.content)
        .ok()
        .and_then(|xml| fav::parse_favorite_note(xml).ok())
        .is_some_and(|stored| {
            stored.own_username == item.own_username
                && stored.source_id == item.source_id
                && stored.matches_edit(
                    &item.device_id,
                    item.version,
                    &item.body_data_id,
                    &body.digest.full_md5,
                )
                && stored.media_items == item.media_items().count()
                && stored.media.iter().zip(item.media_items()).all(|(a, b)| {
                    a.data_id == b.data_id
                        && a.html_id == b.html_id
                        && a.data.as_ref().map(|v| &v.digest.full_md5)
                            == b.data.as_ref().map(|v| &v.digest.full_md5)
                })
        })
}

impl NativeSession {
    pub(crate) fn favorite_upload_view(
        &mut self,
        request: &Request,
        count: usize,
    ) -> anyhow::Result<Self> {
        ensure!(
            self.bound_account().ok() == Some(request.account.as_str())
                && request.generation != 0
                && hex_token(&request.operation, 32)
                && self.favorites_writes.len() < 512
                && !self.favorites_writes.contains(&request.operation),
            "invalid note operation"
        );
        request.plan.validate(count)?;
        let view = self
            .media_view()
            .map_err(|_| anyhow::anyhow!("no session"))?;
        self.favorites_writes.insert(request.operation.clone());
        Ok(view)
    }

    async fn upload_favorite_files(
        &self,
        source_type: u32,
        source_id: &str,
        pending: Vec<PendingFile>,
        current: impl Fn() -> bool + Clone + Send + Sync + 'static,
    ) -> anyhow::Result<Vec<(String, bool, fav::FavoriteCdnFile)>> {
        let checks: Vec<_> = pending
            .iter()
            .map(|p| p.check(source_type, source_id))
            .collect();
        let mut uploaded = Vec::with_capacity(pending.len());
        let guard = || {
            ensure!(current(), "favorite scope ended");
            Ok(())
        };
        let mut hits = HashMap::new();
        for chunk in checks.chunks(fav::CHECK_LIMIT) {
            let result = self
                .rpc
                .run_guarded(guard, |client| async move {
                    client.favorites_check_fast_upload(chunk).await
                })
                .await;
            match result {
                Ok(found) => {
                    for hit in found {
                        if hit.found()
                            && chunk.iter().any(|c| c.data_id == hit.data_id)
                            && hit.aes_key.len() == 32
                            && hit.aes_key.bytes().all(|v| v.is_ascii_hexdigit())
                        {
                            ensure!(
                                hits.insert(hit.data_id.clone(), hit).is_none(),
                                "ambiguous upload ticket"
                            );
                        }
                    }
                }
                Err(e) if wechat_ext_rpc::is_session_rejected_any(&e) => return Err(e),
                Err(_) => guard()?, // No quick-upload result; use the authenticated CDN.
            }
        }
        let mut cdn: Option<BoundCdn> = None;
        for (part, check) in pending.into_iter().zip(checks) {
            guard()?;
            let thumb = part.thumbnail;
            let id = part.data_id.clone();
            let file = if let Some(found) = hits.remove(&check.data_id) {
                fav::FavoriteCdnFile {
                    url: found.file_id,
                    key: found.aes_key,
                    digest: check.digest,
                }
            } else {
                if cdn.is_none() {
                    let config = self.client.cdn_config_guarded(guard).await?;
                    let scope = self.direct_cdn.clone().map(|allowed| {
                        let valid = current.clone();
                        Arc::new(move || valid() && allowed.load(Ordering::Acquire)) as CdnFence
                    });
                    cdn = Some(bind_cdn(
                        config,
                        Duration::from_secs(60),
                        &self.transport,
                        scope,
                    )?);
                }
                let client = cdn.as_ref().context("missing favorite CDN")?;
                let source = part.prepare()?;
                guard()?;
                let mut result = client
                    .upload_favorite_source_with_refresh_async(
                        &source,
                        client.http.as_ref(),
                        self.transport.clock.as_ref(),
                        || async {
                            guard()?;
                            let refreshed = self.client.cdn_config_guarded(guard).await?;
                            // Never grant a new destination to a live upload. The
                            // existing scoped transport still validates every route.
                            guard()?;
                            Ok(refreshed)
                        },
                    )
                    .await?;
                ensure!(
                    result.digest.full_md5 == check.digest.full_md5
                        && result.digest.size == check.digest.size,
                    "favorite CDN receipt mismatch"
                );
                result.digest = check.digest;
                result
            };
            guard()?;
            uploaded.push((id, thumb, file));
        }
        Ok(uploaded)
    }

    async fn upload_note_files(
        &self,
        item: &mut Item,
        pending: Vec<PendingFile>,
        current: impl Fn() -> bool + Clone + Send + Sync + 'static,
    ) -> anyhow::Result<()> {
        for (id, thumb, file) in self
            .upload_favorite_files(item.source_type().code(), &item.source_id, pending, current)
            .await?
        {
            if id == item.body_data_id {
                ensure!(item.body.is_none() && !thumb, "duplicate note body");
                item.body = Some(file);
            } else {
                let dest = item
                    .media_items_mut()
                    .find(|m| m.data_id == id && !m.carried_over)
                    .context("unknown note attachment")?;
                let slot = if thumb {
                    &mut dest.thumb
                } else {
                    &mut dest.data
                };
                ensure!(slot.is_none(), "duplicate attachment");
                *slot = Some(file);
            }
        }
        Ok(())
    }

    fn remember_conflict(&self, note_id: u32, operation: String, edit: Edit) -> ResultState {
        if let Ok(mut slot) = self.note_conflict.lock() {
            *slot = Some(Conflict {
                note_id,
                operation,
                edit,
                at: Instant::now(),
            });
            ResultState::Conflict
        } else {
            ResultState::Rejected
        }
    }

    async fn apply_note(
        &self,
        request: Request,
        files: Vec<File>,
        submitted: &AtomicBool,
        current: impl Fn() -> bool + Clone + Send + Sync + 'static,
    ) -> anyhow::Result<ResultState> {
        ensure!(
            current() && request.account == self.expected_account,
            "account revoked"
        );
        if let Plan::Chat { selection } = request.plan {
            return self
                .save_chat_favorite(request.operation, selection, files, submitted, current)
                .await;
        }
        let state = self.rpc.export_account_state()?;
        ensure!(state.own_username == request.account, "foreign account");
        let device = fav::favorite_note_device_id(&state.device.device_id)?;
        drop(state);
        let now = u64::try_from(
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)?
                .as_millis(),
        )?;
        let operation = request.operation;
        let handoff = || {
            ensure!(current(), "favorite scope ended");
            ensure!(!submitted.swap(true, Ordering::AcqRel), "duplicate handoff");
            Ok(())
        };
        let (item, xml, version, edit) = match request.plan {
            Plan::Copy {
                conflict,
                year,
                month,
                day,
            } => {
                let mut slot = self
                    .note_conflict
                    .lock()
                    .map_err(|_| anyhow::anyhow!("unavailable conflict"))?;
                let entry = slot
                    .as_ref()
                    .filter(|entry| {
                        entry.operation == conflict
                            && entry.at.elapsed() < Duration::from_secs(600)
                            && entry.edit.item.own_username == request.account
                            && entry.edit.item.device_id == device
                    })
                    .context("expired note conflict")?;
                let copy = entry.edit.conflict_copy(
                    &fav::favorite_note_source_id(now, random()?),
                    &fav::favorite_note_conflict_title("", year, month, day)?,
                )?;
                let xml = copy.xml()?;
                *slot = None; // This explicit save-as-copy is single use.
                (copy.item, xml, None, None)
            }
            plan => {
                let (blocks, version, previous) = match plan {
                    Plan::Create { blocks } => (blocks, None, None),
                    Plan::Edit { version, blocks } => {
                        let old = self
                            .fresh_favorite(version.id, current.clone())
                            .await
                            .map_err(|_| anyhow::anyhow!("no favorite"))?;
                        ensure!(version.matches(&old) && current(), "stale favorite");
                        let previous =
                            fav::parse_favorite_note(std::str::from_utf8(&old.content)?)?;
                        (blocks, Some(version), Some(previous))
                    }
                    Plan::Copy { .. } | Plan::Chat { .. } => unreachable!(),
                };
                let (mut edit, pending) = prepare_edit(
                    previous.as_ref(),
                    &request.account,
                    &device,
                    now,
                    blocks,
                    files,
                    current.clone(),
                )
                .await?;
                self.upload_note_files(&mut edit.item, pending, current.clone())
                    .await?;
                let xml = edit.xml()?;
                if let Some(version) = version.as_ref() {
                    let prior = self
                        .fresh_favorite(version.id, current.clone())
                        .await
                        .map_err(|_| anyhow::anyhow!("no prior"))?;
                    ensure!(current() && !prior.deleted, "note removed");
                    if !version.matches(&prior) {
                        return Ok(self.remember_conflict(version.id, operation, edit));
                    }
                }
                (edit.item.clone(), xml, version, Some(edit))
            }
        };
        let id = if let Some(ref target) = version {
            let id = target.id;
            let result = self
                .rpc
                .run_guarded(handoff, |client| async move {
                    client.favorites_edit(id, &xml).await
                })
                .await?;
            let body = item.body.as_ref().context("no note body")?;
            let own = result.is_own_edit(
                &device,
                item.version,
                &item.body_data_id,
                &body.digest.full_md5,
            );
            if !own && result.ret == fav::EDIT_VERSION_CONFLICT {
                return Ok(self.remember_conflict(id, operation, edit.context("no edit")?));
            }
            if !own && !result.applied() {
                return Ok(ResultState::Rejected);
            }
            if !result.failed_file_ids.is_empty() {
                return Ok(ResultState::Unknown(None));
            }
            id
        } else {
            let add = fav::FavoriteAddRequest {
                client_id: format!(
                    "{}{}",
                    u64::from_str_radix(&operation[..15], 16)?,
                    now / 1000
                ),
                item_type: item.item_type(),
                source_type: item.source_type().code(),
                source_id: item.source_id.clone(),
                xml,
            };
            let reply = self
                .rpc
                .run_guarded(
                    handoff,
                    |client| async move { client.favorites_add(&add).await },
                )
                .await?;
            if reply.ret != 0 {
                return Ok(ResultState::Rejected);
            }
            if !reply.applied() || !reply.failed_file_ids.is_empty() {
                return Ok(ResultState::Unknown((reply.id > 0).then_some(reply.id)));
            }
            reply.id
        };
        let acknowledged = version.is_none().then_some(id);
        if let Some(id) = acknowledged {
            if let Ok(mut pending) = self.favorite_save_readback.lock() {
                *pending = Some(PendingFavoriteReadback {
                    operation: operation.clone(),
                    owner: request.account.clone(),
                    id,
                    declaration: FavoriteWitness::Note(Box::new(item.clone())),
                    acknowledged_at: Instant::now(),
                });
            }
        }
        let readback = self.fresh_favorite(id, current.clone()).await;
        Ok(match readback {
            Ok(detail)
                if current()
                    && version
                        .as_ref()
                        .is_none_or(|prior| detail.sequence > prior.sequence)
                    && matches_note(&detail, &item) =>
            {
                // A verified edit supersedes only this note's old copy.
                // A failed readback, create or unrelated edit is not evidence.
                if version.is_some() {
                    if let Ok(mut slot) = self.note_conflict.lock() {
                        clear_note_conflict(&mut slot, &request.account, id);
                    }
                }
                ResultState::Accepted(id)
            }
            _ => ResultState::Unknown(acknowledged),
        })
    }

    pub(crate) async fn upload_favorite(
        &self,
        request: Request,
        files: Vec<File>,
        allowed: impl Fn() -> bool + Send + Sync + Clone + 'static,
    ) -> Value {
        let submitted = AtomicBool::new(false);
        let lease = self.client.account_lease().ok();
        let current = move || allowed() && lease.as_ref().is_some_and(|l| l.current());
        let state = tokio::select! {
            biased;
            _ = async {
                while current() { tokio::time::sleep(Duration::from_millis(80)).await; }
            } => None,
            result = tokio::time::timeout(Duration::from_secs(600), self.apply_note(request,files,&submitted,current.clone())) =>
                result.ok().and_then(Result::ok)
        };
        let state = state.unwrap_or_else(|| {
            if submitted.load(Ordering::Acquire) {
                ResultState::Unknown(None)
            } else {
                ResultState::Unsent
            }
        });
        let receipt = match state {
            ResultState::Unsent => json!({"outcome":"not_submitted"}),
            ResultState::Rejected => json!({"outcome":"rejected"}),
            ResultState::Unknown(id) => json!({"outcome":"needs_review","id":id}),
            ResultState::Conflict => {
                json!({"outcome":"rejected","noteSaveIssue":"version_conflict"})
            }
            ResultState::Accepted(id) => json!({"outcome":"accepted","id":id}),
        };
        json!({"kind":"cloud_favorite_write","account":self.expected_account,"cloudFavoriteWrite":receipt})
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[tokio::test]
    async fn note_create_readback_edit_and_conflict_copy_use_upstream_format() {
        let (mut note, files) = prepare_edit(
            None,
            "owner",
            "device",
            1_780_000_000_001,
            vec![Block::Text {
                text: "收藏 & <文字>\n第二行".into(),
            }],
            vec![],
            || true,
        )
        .await
        .unwrap();
        assert_eq!(files.len(), 1);
        assert_eq!(
            note.item.html().unwrap(),
            fav::favorite_note_html("收藏 & <文字>\n第二行")
        );
        note.item.body = Some(fav::FavoriteCdnFile {
            url: "url".into(),
            key: "01".repeat(16),
            digest: files[0].digest.clone(),
        });
        let xml = note.xml().unwrap();
        let detail = Detail {
            id: 14,
            sequence: 30,
            updated: 100,
            deleted: false,
            content: xml.as_bytes().to_vec(),
        };
        assert!(matches_note(&detail, &note.item));
        let card = assets::post_note(&detail, "owner").expect("shareable own note");
        assert_eq!(card.favorite_id, 14);
        assert_eq!(card.items.len(), 2);
        assert!(card.items[0]
            .fields
            .iter()
            .any(|(key, _)| key == "cdndatakey"));
        assert!(!card.items[0]
            .fields
            .iter()
            .any(|(key, _)| key == "datasourcepath"));
        assert!(assets::post_note(&detail, "other").is_none());
        let input = json!({"kind":"favorite_note","id":14,"sequence":30,"revision":assets::revision(&detail)});
        let mut untrusted = input.clone();
        untrusted["material"] = json!({});
        assert!(
            serde_json::from_value::<wechat_ext_moments::MomentPostShareCard>(untrusted).is_err()
        );
        let mut draft =
            serde_json::from_value::<wechat_ext_moments::MomentPostShareCard>(input).unwrap();
        if let wechat_ext_moments::MomentPostShareCard::FavoriteNote { material, .. } = &mut draft {
            *material = Some(Box::new(card));
        }
        assert!(wechat_ext_moments::validate_share_card(&draft).is_ok());
        assert!(!serde_json::to_string(&draft)
            .unwrap()
            .contains("cdndatakey"));
        let stored = fav::parse_favorite_note(&xml).unwrap();
        let version = Version {
            id: 14,
            sequence: 30,
            revision: assets::revision(&detail),
        };
        assert!(version.matches(&detail));
        let (mut edit, files) = prepare_edit(
            Some(&stored),
            "owner",
            "device",
            1_780_000_010_001,
            vec![Block::Text {
                text: "修改".into(),
            }],
            vec![],
            || true,
        )
        .await
        .unwrap();
        edit.item.body = Some(fav::FavoriteCdnFile {
            url: "url-2".into(),
            key: "02".repeat(16),
            digest: files[0].digest.clone(),
        });
        assert_eq!(edit.item.version, 2);
        assert!(!matches_note(&detail, &edit.item));
        let copy = edit
            .conflict_copy(
                "new-source",
                &fav::favorite_note_conflict_title("", 2026, 12, 13).unwrap(),
            )
            .unwrap();
        assert_ne!(copy.item.source_id, edit.item.source_id);
        assert!(copy.xml().is_ok());
        let mut slot = Some(Conflict {
            note_id: 14,
            operation: "a".repeat(32),
            edit,
            at: Instant::now(),
        });
        clear_note_conflict(&mut slot, "other", 14);
        clear_note_conflict(&mut slot, "owner", 15);
        assert!(slot.is_some());
        clear_note_conflict(&mut slot, "owner", 14);
        assert!(slot.is_none());
        assert!(prepare_edit(
            Some(&stored),
            "other",
            "device",
            1_780_000_010_001,
            vec![],
            vec![],
            || true
        )
        .await
        .is_err());
        assert!(prepare_edit(
            Some(&stored),
            "owner",
            "device",
            1_780_000_010_001,
            vec![Block::Keep {
                anchor: "0".repeat(64)
            }],
            vec![],
            || true
        )
        .await
        .is_err());
    }
    #[tokio::test]
    async fn note_upload_binds_private_descriptor_hash_and_reuses_confirmed_attachment() {
        use crate::attachment_sink::tests::Temporary;
        use std::io::Write as _;
        let (tmp, mut file) = Temporary::new();
        let bytes = b"private file fixture";
        file.write_all(bytes).unwrap();
        let digest = hex::encode(Sha256::digest(bytes));
        let frozen = || Frozen {
            size: bytes.len() as u64,
            sha256: digest.clone(),
        };
        assert!(verify_frozen(&file, &frozen(), MediaKind::File, false, &|| false).is_err());
        assert!(verify_frozen(
            &file,
            &Frozen {
                sha256: "a".repeat(64),
                ..frozen()
            },
            MediaKind::File,
            false,
            &|| true
        )
        .is_err());
        let block = Block::Upload {
            media: MediaKind::File,
            title: "memo.txt".into(),
            format: "txt".into(),
            duration: 0,
            file: frozen(),
            thumb: None,
        };
        validate_blocks(std::slice::from_ref(&block), 1, false).unwrap();
        let (mut draft, mut files) = prepare_edit(
            None,
            "owner",
            "device",
            1_780_000_000_001,
            vec![
                Block::Text {
                    text: "hello".into(),
                },
                block,
            ],
            vec![tmp.open()],
            || true,
        )
        .await
        .unwrap();
        assert_eq!(files.len(), 2);
        let data = files.remove(0);
        assert_eq!(data.digest, fav::FavoriteFileDigest::of(bytes).unwrap());
        assert_eq!(
            data.check(6, &draft.item.source_id).data_id,
            format!("{}0", data.data_id)
        );
        draft.item.media_items_mut().next().unwrap().data = Some(fav::FavoriteCdnFile {
            url: "file".into(),
            key: "02".repeat(16),
            digest: data.digest.clone(),
        });
        assert!(data.prepare().is_ok());
        draft.item.body = Some(fav::FavoriteCdnFile {
            url: "body".into(),
            key: "01".repeat(16),
            digest: files.remove(0).digest,
        });
        let xml = draft.xml().unwrap();
        let stored = fav::parse_favorite_note(&xml).unwrap();
        assert!(stored.is_editable());
        let anchor = hex::encode(Sha256::digest(stored.media[0].html_id.as_bytes()));
        let (edit, pending) = prepare_edit(
            Some(&stored),
            "owner",
            "device",
            1_780_000_010_001,
            vec![
                Block::Keep { anchor },
                Block::Text {
                    text: "update".into(),
                },
            ],
            vec![],
            || true,
        )
        .await
        .unwrap();
        assert_eq!(pending.len(), 1, "only the changed body needs storage");
        assert_eq!(
            edit.item.media_items().next().unwrap().data,
            stored.media[0].data
        );
        assert_eq!(edit.item.version, 2);
        let detail = Detail {
            id: 14,
            sequence: 30,
            updated: 100,
            deleted: false,
            content: xml.into_bytes(),
        };
        assert!(matches_note(&detail, &draft.item));
        assert_eq!(
            assets::list_metadata(&detail, 18).unwrap()["caption"],
            "hello"
        );
    }

    #[test]
    fn note_plan_rejects_unreviewed_references_files_lengths_and_locations() {
        let parse = |v: Value| serde_json::from_value::<Plan>(v);
        let text = |v: &str| json!({"kind":"create","blocks":[{"kind":"text","text":v}]});
        assert!(parse(text("a")).unwrap().validate(0).is_ok());
        assert!(parse(text("a")).unwrap().validate(1).is_err());
        assert!(parse(text(" ")).unwrap().validate(0).is_err());
        assert!(parse(text(&"x".repeat(fav::NOTE_LINE_LIMIT + 1)))
            .unwrap()
            .validate(0)
            .is_err());
        assert!(
            parse(json!({"kind":"create","blocks":[{"kind":"keep","anchor":"0".repeat(64)}]}))
                .unwrap()
                .validate(0)
                .is_err()
        );
        let mut file = json!({"kind":"create","blocks":[{"kind":"upload","media":"file","title":"memo.pdf",
            "format":"pdf","duration":0,"file":{"size":6,"sha256":"a".repeat(64)}}]});
        assert!(parse(file.clone()).unwrap().validate(1).is_ok());
        assert!(parse(file.clone()).unwrap().validate(0).is_err());
        file["blocks"][0]["title"] = json!("../other");
        assert!(parse(file.clone()).unwrap().validate(1).is_err());
        file["blocks"][0]["url"] = json!("file:///foo");
        assert!(parse(file).is_err());
    }
}
