use super::*;
use base64::{engine::general_purpose::STANDARD, Engine};
use std::collections::BTreeMap;
use wechat_ext_favorites::{
    Change, Detail, FavoriteTagBatchStatus, NoteRegistration, Write, BATCH_DELETE_LIMIT,
    BATCH_LIMIT, BATCH_TAG_LIMIT,
};
use wechat_protocol::favorites::{
    favorite_data_id, favorite_file_key, is_group, FavoriteAddRequest, FavoriteCdnFile,
    FavoriteChatItem, FavoriteFastUploadCheck, FavoriteFileDigest, FavoriteFileType,
    FavoriteLocationContent, FavoriteMediaContent, FavoriteMessageContent, FavoriteMessageSource,
    PreparedFavoriteSource, NOTE_FILE_SIZE_LIMIT,
};

#[path = "native_session_favorite_content.rs"]
mod content;

#[path = "favorite_assets.rs"]
pub(crate) mod assets;

#[path = "favorite_notes.rs"]
pub(crate) mod notes;

#[path = "favorite_tags.rs"]
pub(crate) mod tags;

// One same-session witness. The exact uploaded declaration (including its
// receipts) never crosses FFI or goes into the on-disk pending journal.
enum FavoriteWitness {
    Inline(Arc<Write>),
    Note(Box<wechat_protocol::favorites::FavoriteRichNoteItem>),
    Chat(Box<wechat_protocol::favorites::FavoriteChatItem>),
}

pub(super) struct PendingFavoriteReadback {
    operation: String,
    owner: String,
    id: u32,
    declaration: FavoriteWitness,
    acknowledged_at: std::time::Instant,
}

impl PendingFavoriteReadback {
    fn expired(&self) -> bool {
        self.acknowledged_at.elapsed() >= std::time::Duration::from_secs(600)
    }

    fn confirms(&self, operation: &str, detail: &Detail, owner: &str) -> bool {
        !self.expired()
            && self.operation == operation
            && self.owner == owner
            && detail.sequence != 0
            && detail.id == self.id
            && match &self.declaration {
                FavoriteWitness::Inline(value) => {
                    value.matches_inline_readback(detail, self.id, owner)
                }
                FavoriteWitness::Note(item) => notes::matches_note(detail, item),
                FavoriteWitness::Chat(item) => notes::matches_chat(detail, item),
            }
    }
}

#[derive(serde::Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct CloudFavoriteWrite {
    pub(crate) operation: String,
    pub(crate) kind: String,
    pub(crate) id: Option<u32>,
    pub(crate) sequence: Option<u32>,
    pub(crate) text: Option<String>,
    pub(crate) tags: Option<Vec<String>>,
    pub(crate) title: Option<String>,
    pub(crate) address: Option<String>,
    // A location pin (`save_location`).
    pub(crate) lat: Option<f64>,
    pub(crate) lng: Option<f64>,
    pub(crate) scale: Option<i32>,
    pub(crate) label: Option<String>,
    pub(crate) poiname: Option<String>,
    pub(crate) poiid: Option<String>,
    // The chat message a location, picture or video favorite is made from.
    pub(crate) thread: Option<String>,
    pub(crate) server_id: Option<String>,
    pub(crate) sender: Option<String>,
    pub(crate) outgoing: Option<bool>,
    pub(crate) created_at: Option<u32>,
    // A picture or video (`save_chat_media`): the message's `protectedPacket`
    // in base64 and a video's length in seconds.
    pub(crate) media_kind: Option<String>,
    pub(crate) packet: Option<String>,
    pub(crate) seconds: Option<u32>,
    touch: Option<notes::Touch>,
    targets: Option<Vec<CloudFavoriteMutationTarget>>,
}

#[derive(serde::Deserialize)]
#[serde(deny_unknown_fields)]
struct CloudFavoriteMutationTarget {
    id: u32,
    sequence: u32,
}

fn batch_targets(command: &CloudFavoriteWrite, limit: usize) -> Option<Vec<(u32, u32)>> {
    let targets = command.targets.as_deref()?;
    if !(2..=limit).contains(&targets.len())
        || !targets
            .iter()
            .all(|target| target.id > 0 && target.sequence > 0)
        || !targets.windows(2).all(|pair| pair[0].id < pair[1].id)
        || command.id.is_some()
        || command.sequence.is_some()
        || command.text.is_some()
        || command.title.is_some()
        || command.address.is_some()
    {
        return None;
    }
    Some(
        targets
            .iter()
            .map(|target| (target.id, target.sequence))
            .collect(),
    )
}

fn delete_batch_targets(command: &CloudFavoriteWrite) -> Option<Vec<(u32, u32)>> {
    (command.kind == "delete_batch" && command.tags.is_none()).then_some(())?;
    batch_targets(command, BATCH_DELETE_LIMIT)
}

fn add_tags_batch_targets(command: &CloudFavoriteWrite) -> Option<Vec<(u32, u32)>> {
    let tags = command.tags.as_deref()?;
    let mut unique = std::collections::BTreeSet::new();
    if command.kind != "add_tags_batch"
        || !(1..=12).contains(&tags.len())
        || !tags.iter().all(|tag| {
            !tag.is_empty()
                && tag.len() <= 80
                && tag.trim() == tag
                && !tag
                    .chars()
                    .any(|c| c.is_control() || matches!(c, ',' | '，'))
                && unique.insert(tag)
        })
    {
        return None;
    }
    batch_targets(command, BATCH_TAG_LIMIT)
}

fn tag_batch_status(status: FavoriteTagBatchStatus) -> &'static str {
    match status {
        FavoriteTagBatchStatus::Confirmed => "confirmed",
        FavoriteTagBatchStatus::Unchanged => "unchanged",
        FavoriteTagBatchStatus::Rejected => "rejected",
        FavoriteTagBatchStatus::NotSubmitted => "not_submitted",
        FavoriteTagBatchStatus::NeedsReview => "needs_review",
    }
}

/// Only redacted evidence from the inline AddFav submission. The write
/// outcome and review fence do not depend on these optional labels.
#[derive(Clone, Copy, serde::Serialize)]
#[serde(rename_all = "snake_case")]
enum InlineSaveIssue {
    RegistrationRefused,
    RegistrationResourcesRefused,
    RegistrationUnconfirmed,
    ReadbackUnconfirmed,
}

fn favorite_save_rejection_code(error: &anyhow::Error) -> Option<i32> {
    if error.is::<NativeRequestNotSubmitted>() {
        return None;
    }
    wechat_ext_rpc::ExtensionServiceRejected::find(error)
        .filter(|reason| {
            reason.service == wechat_ext_rpc::ExtensionService::Favorites && reason.code != 0
        })
        .map(|reason| reason.code)
        .or_else(|| {
            wechat_protocol::ServiceRejected::find(error)
                .filter(|reason| {
                    reason.service == wechat_protocol::Service::Favorites && reason.code != 0
                })
                .map(|reason| reason.code)
        })
}

fn inline_save_issue(
    inline_save: bool,
    handed_off: bool,
    result: &anyhow::Result<NoteRegistration>,
) -> Option<InlineSaveIssue> {
    if !inline_save || !handed_off {
        return None;
    }
    match result {
        Ok(NoteRegistration::AwaitingReadback { id }) if *id > 0 => {
            Some(InlineSaveIssue::ReadbackUnconfirmed)
        }
        Err(error) if !error.is::<NativeRequestNotSubmitted>() => {
            Some(match favorite_save_rejection_code(error) {
                Some(wechat_protocol::favorites::ADD_MISSING_FILES) => {
                    InlineSaveIssue::RegistrationResourcesRefused
                }
                Some(_) => InlineSaveIssue::RegistrationRefused,
                None => InlineSaveIssue::RegistrationUnconfirmed,
            })
        }
        _ => None,
    }
}

fn inline_save_rejection_code(
    issue: Option<InlineSaveIssue>,
    result: &anyhow::Result<NoteRegistration>,
) -> Option<i32> {
    match issue {
        Some(
            InlineSaveIssue::RegistrationRefused | InlineSaveIssue::RegistrationResourcesRefused,
        ) => result.as_ref().err().and_then(favorite_save_rejection_code),
        _ => None,
    }
}

#[derive(serde::Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct CloudFavoriteTagIndexTarget {
    id: u32,
    sequence: u32,
}

impl NativeSession {
    fn favorite_current(
        &self,
        expected: &str,
        allowed: Arc<AtomicBool>,
        scope: Arc<AtomicBool>,
        scene: Arc<AtomicBool>,
    ) -> Result<impl Fn() -> bool + Clone + use<>, SessionError> {
        self.ensure_identity()?;
        if expected != self.expected_account {
            return Err(SessionError::AccountMismatch);
        }
        let lease = self.client.account_lease().map_err(classify)?;
        Ok(move || {
            lease.current()
                && allowed.load(Ordering::Acquire)
                && scope.load(Ordering::Acquire)
                && scene.load(Ordering::Acquire)
        })
    }

    fn retain_save_readback(
        &mut self,
        operation: String,
        result: &anyhow::Result<NoteRegistration>,
        declaration: Arc<Write>,
    ) {
        let Ok(mut pending) = self.favorite_save_readback.lock() else {
            return;
        };
        // Replacing or clearing the one slot does not touch the write fence.
        *pending = match result {
            Ok(NoteRegistration::AwaitingReadback { id }) if *id > 0 => {
                Some(PendingFavoriteReadback {
                    operation,
                    owner: self.expected_account.clone(),
                    id: *id,
                    declaration: FavoriteWitness::Inline(declaration),
                    acknowledged_at: std::time::Instant::now(),
                })
            }
            _ => None,
        };
    }

    pub(crate) async fn cloud_favorite_detail(
        &self,
        expected: &str,
        id: u32,
        verify_favorite_save: Option<&str>,
        allowed: Arc<AtomicBool>,
        scope: Arc<AtomicBool>,
        scene: Arc<AtomicBool>,
    ) -> Result<serde_json::Value, SessionError> {
        let current = self.favorite_current(expected, allowed, scope, scene)?;
        let detail = self.fresh_favorite(id, current.clone()).await?;
        if !current() {
            return Err(SessionError::Terminal);
        }
        let fields = detail_fields(&detail.content);
        let (title, mut body, tags) = fields.unwrap_or_default();
        if body.is_empty() && !detail.deleted {
            body = content::preview_text(&detail.content);
        }
        let mut tags = (!detail.deleted).then_some(tags).flatten();
        let editable_tags =
            tags.is_some() && wechat_ext_favorites::exact_batch_tags(&detail.content) == tags;
        if tags::uses_ids(&detail) {
            tags = self
                .read_catalog(None, false, current.clone())
                .await
                .ok()
                .and_then(|c| c.names(&detail));
        }
        let editable = !detail.deleted && plain_edit_shape(&detail.content, expected).is_some();
        let editable_link =
            !detail.deleted && content::link_edit(&detail.content, expected).is_some();
        let link = (!detail.deleted)
            .then(|| content::web_link(&detail.content))
            .flatten();
        let verified_favorite_save =
            self.favorite_save_readback
                .lock()
                .ok()
                .and_then(|mut pending| {
                    if pending
                        .as_ref()
                        .is_some_and(PendingFavoriteReadback::expired)
                    {
                        *pending = None;
                    }
                    verify_favorite_save.filter(|operation| {
                        pending
                            .as_ref()
                            .is_some_and(|witness| witness.confirms(operation, &detail, expected))
                    })
                });
        if !current() {
            return Err(SessionError::Terminal);
        }

        Ok(serde_json::json!({
            "kind": "cloud_favorite_detail", "account": self.expected_account, "cloudFavoriteDetail": {
                "id": id, "sequence":detail.sequence, "deleted":detail.deleted,
                "title": if detail.deleted { "" } else { &title },
                "body": if detail.deleted { "" } else { &body },
                "tags": tags, "editableTags": editable_tags, "editableText": editable, "editableLink": editable_link,
                "rich": assets::detail_view(&detail, link, expected),
                "verifiedFavoriteSaveOperation": verified_favorite_save,
            }
        }))
    }

    /// Read missing tag metadata without advancing the cloud delta cursor.
    pub(crate) async fn cloud_favorite_tag_index(
        &self,
        expected: &str,
        targets: Vec<CloudFavoriteTagIndexTarget>,
        allowed: Arc<AtomicBool>,
        scope: Arc<AtomicBool>,
        scene: Arc<AtomicBool>,
    ) -> Result<serde_json::Value, SessionError> {
        let current = self.favorite_current(expected, allowed, scope, scene)?;
        let ids = tag_index_ids(&targets).ok_or(SessionError::InvalidPage)?;
        if !current() {
            return Err(SessionError::Terminal);
        }
        let before = current.clone();
        let items = wechat_ext_favorites::FavoritesRpcClient::new(&self.rpc)
            .favorites_details_guarded(ids, move || {
                anyhow::ensure!(before(), "Favorite tag index scope ended");
                Ok(())
            })
            .await
            .map_err(classify)?;
        if !current() {
            return Err(SessionError::Terminal);
        }
        let mut items: BTreeMap<_, _> = items.into_iter().map(|item| (item.id, item)).collect();
        let mut labels = self.project_catalog(&items, current.clone()).await;
        if !current() {
            return Err(SessionError::Terminal);
        }
        let entries = targets
            .iter()
            .map(|target| {
                let item = items.remove(&target.id).ok_or(SessionError::InvalidPage)?;
                let mut entry = tag_index_entry(target, &item);
                if entry["inspected"] == true {
                    if let Some(names) = labels.remove(&target.id) {
                        entry["tags"] = serde_json::json!(names);
                    }
                }
                Ok(entry)
            })
            .collect::<Result<Vec<_>, SessionError>>()?;
        Ok(serde_json::json!({
            "kind": "cloud_favorite_tag_index", "account": self.expected_account,
            "cloudFavoriteTagIndex": {"entries": entries},
        }))
    }

    pub(crate) async fn fresh_favorite(
        &self,
        id: u32,
        current: impl Fn() -> bool + Send + 'static,
    ) -> Result<Detail, SessionError> {
        if !current() || id == 0 {
            return Err(SessionError::InvalidPage);
        }
        let mut items = wechat_ext_favorites::FavoritesRpcClient::new(&self.rpc)
            .favorites_details_guarded(vec![id], move || {
                anyhow::ensure!(current(), "Favorite detail scope ended");
                Ok(())
            })
            .await
            .map_err(classify)?;
        items
            .pop()
            .filter(|value| value.id == id)
            .ok_or(SessionError::InvalidPage)
    }

    pub(crate) async fn cloud_favorite_write(
        &mut self,
        expected: &str,
        command: CloudFavoriteWrite,
        allowed: Arc<AtomicBool>,
        scope: Arc<AtomicBool>,
        scene: Arc<AtomicBool>,
    ) -> Result<serde_json::Value, SessionError> {
        let reply = |outcome: &str, id: Option<u32>| {
            serde_json::json!({"kind":"cloud_favorite_write","account":expected,
                "cloudFavoriteWrite":{"outcome":outcome,"id":id}})
        };
        let authorized = allowed.clone();
        let current = self.favorite_current(expected, allowed, scope, scene)?;
        if !current()
            || command.operation.len() != 32
            || !command
                .operation
                .bytes()
                .all(|b| b.is_ascii_digit() || matches!(b, b'a'..=b'f'))
            || self.favorites_writes.len() >= 512
            || self.favorites_writes.contains(&command.operation)
        {
            return Ok(reply("not_submitted", None));
        }
        if command.kind == "touch_chat" || command.touch.is_some() {
            let (Some(touch), Some(id), Some(sequence)) =
                (command.touch, command.id, command.sequence)
            else {
                return Ok(reply("not_submitted", None));
            };
            if command.kind != "touch_chat"
                || command.targets.is_some()
                || command.tags.is_some()
                || command.title.is_some()
                || command.address.is_some()
                || command.text.is_some()
                || id == 0
                || sequence == 0
                || sequence == u32::MAX
            {
                return Ok(reply("not_submitted", None));
            }
            let Ok(before) = self.fresh_favorite(id, current.clone()).await else {
                return Ok(reply("not_submitted", None));
            };
            let Ok(now) = wechat_protocol::wire::unix_time() else {
                return Ok(reply("not_submitted", None));
            };
            if !current()
                || before.updated >= now
                || !touch.matches(&before, expected, id, sequence)
                || !self.favorites_writes.insert(command.operation)
            {
                return Ok(reply("not_submitted", None));
            }
            let handed_off = AtomicBool::new(false);
            let result = self
                .rpc
                .run_guarded(
                    || {
                        anyhow::ensure!(
                            current() && !handed_off.swap(true, Ordering::AcqRel),
                            "refresh scope ended"
                        );
                        Ok(())
                    },
                    |client| async move { client.favorites_touch(id, now).await },
                )
                .await;
            let Ok(ack) = result else {
                return Ok(reply(
                    if handed_off.load(Ordering::Acquire) {
                        "needs_review"
                    } else {
                        "not_submitted"
                    },
                    None,
                ));
            };
            if ack.ret != 0 {
                return Ok(reply("rejected", None));
            }
            let update_time = if ack.update_time > 0 {
                ack.update_time
            } else {
                now
            };
            let result = self.fresh_favorite(id, current.clone()).await;
            let verified = result.is_ok_and(|row| {
                current()
                    && row.sequence > sequence
                    && row.sequence >= ack.update_seq
                    && row.updated == update_time
                    && row.updated > before.updated
                    && touch.matches(&row, expected, id, row.sequence)
            });
            return Ok(if verified {
                reply("accepted", Some(id))
            } else {
                reply("needs_review", None)
            });
        }
        if command.kind == "delete_batch" {
            let Some(targets) = delete_batch_targets(&command) else {
                return Ok(reply("not_submitted", None));
            };
            self.favorites_writes.insert(command.operation);
            let sent = Arc::new(AtomicBool::new(false));
            let marker = sent.clone();
            let handoff_scope = current.clone();
            let active = current.clone();
            let outcome = wechat_ext_favorites::FavoritesRpcClient::new(&self.rpc)
                .favorite_delete_batch_guarded(
                    targets,
                    move || {
                        anyhow::ensure!(handoff_scope(), "Favorite deletion confirmation ended");
                        marker.store(true, Ordering::Release);
                        Ok(())
                    },
                    move || {
                        anyhow::ensure!(active(), "Favorite deletion confirmation ended");
                        Ok(())
                    },
                )
                .await;
            if !current() {
                return Err(SessionError::Terminal);
            }
            return Ok(match outcome {
                Ok(Some(items)) => {
                    let results: Vec<_> = items
                        .into_iter()
                        .map(|(id, deleted)| serde_json::json!({"id":id,"deleted":deleted}))
                        .collect();
                    serde_json::json!({"kind":"cloud_favorite_write","account":expected,
                        "cloudFavoriteWrite":{"outcome":"accepted","id":null,"deleteResults":results}})
                }
                Ok(None) => reply("not_submitted", None),
                Err(err)
                    if !sent.load(Ordering::Acquire) || err.is::<NativeRequestNotSubmitted>() =>
                {
                    reply("not_submitted", None)
                }
                // A common post-handoff error does not establish the status
                // of any specific batch item. Keep the review for sync.
                Err(_) => reply("needs_review", None),
            });
        }
        if command.kind == "add_tags_batch" {
            let Some(targets) = add_tags_batch_targets(&command) else {
                return Ok(reply("not_submitted", None));
            };
            let ids: Vec<_> = targets.iter().map(|&(id, _)| id).collect();
            let Some(tags) = command.tags else {
                return Ok(reply("not_submitted", None));
            };
            self.favorites_writes.insert(command.operation);
            let sent = Arc::new(AtomicBool::new(false));
            let marker = sent.clone();
            let handoff_scope = current.clone();
            let active = current.clone();
            let outcome = wechat_ext_favorites::FavoritesRpcClient::new(&self.rpc)
                .favorite_add_tags_batch_guarded(
                    targets,
                    tags,
                    move || {
                        anyhow::ensure!(handoff_scope(), "Favorite tag confirmation ended");
                        marker.store(true, Ordering::Release);
                        Ok(())
                    },
                    move || {
                        anyhow::ensure!(active(), "Favorite tag confirmation ended");
                        Ok(())
                    },
                )
                .await;
            if !current() {
                return Err(SessionError::Terminal);
            }
            return Ok(match outcome {
                Ok(Some(items)) if items.iter().map(|&(id, _)| id).eq(ids) => {
                    let uncertain = items
                        .iter()
                        .any(|&(_, status)| matches!(status, FavoriteTagBatchStatus::NeedsReview));
                    let results: Vec<_> = items.into_iter().map(|(id, status)|
                        serde_json::json!({"id":id,"status":tag_batch_status(status)})).collect();
                    let outcome = if uncertain {
                        "needs_review"
                    } else {
                        "accepted"
                    };
                    serde_json::json!({"kind":"cloud_favorite_write","account":expected,
                        "cloudFavoriteWrite":{"outcome":outcome,"id":null,"tagResults":results}})
                }
                _ if sent.load(Ordering::Acquire) => reply("needs_review", None),
                _ => reply("not_submitted", None),
            });
        }
        if command.targets.is_some() {
            return Ok(reply("not_submitted", None));
        }
        if matches!(command.kind.as_str(), "save_location" | "save_chat_media") {
            let outcome = self
                .favorite_chat_write(expected, &command, &authorized, current)
                .await?;
            return Ok(match outcome {
                ChatSubmit::Accepted(id) => reply("accepted", Some(id)),
                ChatSubmit::Rejected => reply("rejected", None),
                ChatSubmit::NotSubmitted => reply("not_submitted", None),
                ChatSubmit::NeedsReview => reply("needs_review", None),
            });
        }
        let operation = match (
            command.kind.as_str(),
            command.id,
            command.sequence,
            command.text,
            command.tags,
            command.title,
            command.address,
        ) {
            ("save_text", None, None, Some(text), None, None, None) => {
                let (client_id, created) = source_id(&command.operation)?;
                Write::SaveText {
                    client_id,
                    text,
                    created,
                }
            }
            ("save_link", None, None, None, None, Some(title), Some(address)) => {
                let (client_id, created) = source_id(&command.operation)?;
                Write::SaveLink {
                    client_id,
                    title,
                    address,
                    created,
                }
            }
            (
                kind @ ("delete" | "tags" | "edit_text" | "edit_link"),
                Some(id),
                Some(sequence),
                text,
                tags,
                title,
                address,
            ) if id > 0 && sequence > 0 => {
                let guard = current.clone();
                let detail = match self.fresh_favorite(id, guard).await {
                    Ok(value) if !value.deleted && value.sequence == sequence => value,
                    _ => return Ok(reply("not_submitted", None)),
                };
                match (kind, text, tags, title, address) {
                    ("delete", None, None, None, None) => Write::Delete { id },
                    ("tags", None, Some(tags), None, None) => {
                        let existing = wechat_ext_favorites::exact_batch_tags(&detail.content);
                        if existing.as_ref().is_none_or(|v| v == &tags) {
                            return Ok(reply("not_submitted", None));
                        }
                        Write::Tags { id, tags }
                    }
                    ("edit_text", Some(text), None, None, None) => {
                        let Some(revised_xml) = edit_plain_text(&detail.content, expected, &text)
                        else {
                            return Ok(reply("not_submitted", None));
                        };
                        Write::EditText { id, revised_xml }
                    }
                    ("edit_link", None, None, Some(title), Some(address)) => {
                        let Some(revised_xml) = content::link_edit(&detail.content, expected)
                            .and_then(|plan| plan.revise(&title, &address))
                        else {
                            return Ok(reply("not_submitted", None));
                        };
                        Write::EditLink { id, revised_xml }
                    }
                    _ => return Ok(reply("not_submitted", None)),
                }
            }
            _ => return Ok(reply("not_submitted", None)),
        };
        if !current() {
            return Ok(reply("not_submitted", None));
        }
        self.favorites_writes.insert(command.operation.clone());
        let submitted = Arc::new(AtomicBool::new(false));
        let marker = submitted.clone();
        let guard = current.clone();
        let handoff = move || {
            anyhow::ensure!(guard(), "Favorite confirmation ended");
            marker.store(true, Ordering::Release);
            Ok(())
        };
        let inline_save = matches!(&operation, Write::SaveText { .. } | Write::SaveLink { .. });
        let outcome = if inline_save {
            let operation = Arc::new(operation);
            let read_scope = current.clone();
            let result = wechat_ext_favorites::FavoritesRpcClient::new(&self.rpc)
                .favorite_register_inline_guarded(operation.clone(), handoff, move || {
                    anyhow::ensure!(read_scope(), "Favorite confirmation ended");
                    Ok(())
                })
                .await;
            if current() {
                self.retain_save_readback(command.operation, &result, operation);
            }
            result
        } else if matches!(
            &operation,
            Write::Tags { .. } | Write::EditText { .. } | Write::EditLink { .. }
        ) {
            let Some(sequence) = command.sequence else {
                return Ok(reply("not_submitted", None));
            };
            let read_scope = current.clone();
            wechat_ext_favorites::FavoritesRpcClient::new(&self.rpc)
                .favorite_confirm_update_guarded(operation, sequence, handoff, move || {
                    anyhow::ensure!(read_scope(), "Favorite confirmation ended");
                    Ok(())
                })
                .await
        } else {
            wechat_ext_favorites::FavoritesRpcClient::new(&self.rpc)
                .favorite_write_guarded(operation, handoff)
                .await
                .map(|id| NoteRegistration::Confirmed { id })
        };
        // An ack is useful only to the still-current account/scene.
        if !current() {
            return Err(SessionError::Terminal);
        }
        let handed_off = submitted.load(Ordering::Acquire);
        let issue = inline_save_issue(inline_save, handed_off, &outcome);
        let rejection_code = inline_save_rejection_code(issue, &outcome);
        let mut response = match outcome {
            Ok(NoteRegistration::Confirmed { id }) => reply("accepted", Some(id)),
            Ok(NoteRegistration::AwaitingReadback { id }) => reply("needs_review", Some(id)),
            Err(err) if !handed_off || err.is::<NativeRequestNotSubmitted>() => {
                reply("not_submitted", None)
            }
            Err(err)
                if wechat_ext_rpc::ExtensionServiceRejected::find(&err)
                    .is_some_and(|e| e.service == wechat_ext_rpc::ExtensionService::Favorites) =>
            {
                reply("rejected", None)
            }
            Err(_) => reply("needs_review", None),
        };
        if let Some(issue) = issue {
            response["cloudFavoriteWrite"]["inlineSaveIssue"] = serde_json::json!(issue);
        }
        if let Some(code) = rejection_code {
            response["cloudFavoriteWrite"]["saveRejectionCode"] = code.into();
        }
        Ok(response)
    }

    /// Add one chat message to cloud Favorites: a location pin, or a picture or
    /// video whose files go to the Favorites CDN first. The item is built and
    /// its files uploaded entirely before the one add call, so a failure before
    /// that call leaves nothing submitted.
    async fn favorite_chat_write(
        &mut self,
        expected: &str,
        command: &CloudFavoriteWrite,
        authorized: &Arc<AtomicBool>,
        current: impl Fn() -> bool + Clone,
    ) -> Result<ChatSubmit, SessionError> {
        let (client_id, _) = source_id(&command.operation)?;
        let item = if command.kind == "save_location" {
            match chat_location_item(expected, command) {
                Some(item) => item,
                None => return Ok(ChatSubmit::NotSubmitted),
            }
        } else {
            match self
                .chat_media_item(expected, command, authorized, current.clone())
                .await
            {
                Some(item) => item,
                None => return Ok(ChatSubmit::NotSubmitted),
            }
        };
        let Ok(xml) = item.xml() else {
            return Ok(ChatSubmit::NotSubmitted);
        };
        if !current() {
            return Ok(ChatSubmit::NotSubmitted);
        }
        self.favorites_writes.insert(command.operation.clone());
        let request = FavoriteAddRequest {
            client_id,
            item_type: item.item_type(),
            source_type: item.source.source_type().code(),
            source_id: item.source.source_id(),
            xml,
        };
        let outcome = self.client.favorites_add(&request).await;
        if !current() {
            return Err(SessionError::Terminal);
        }
        Ok(match outcome {
            Ok(reply) if reply.ret == 0 => ChatSubmit::Accepted(reply.id),
            Ok(_) => ChatSubmit::Rejected,
            Err(error) if error.is::<NativeRequestNotSubmitted>() => ChatSubmit::NotSubmitted,
            Err(_) => ChatSubmit::NeedsReview,
        })
    }

    /// Build a picture or video favorite from its chat message: decode the
    /// message, fetch the advertised plaintext, put both files on the Favorites
    /// CDN (the fast-upload check first), then return the item. `None` means
    /// nothing was submitted.
    async fn chat_media_item(
        &self,
        expected: &str,
        command: &CloudFavoriteWrite,
        authorized: &Arc<AtomicBool>,
        current: impl Fn() -> bool + Clone,
    ) -> Option<FavoriteChatItem> {
        let image = match command.media_kind.as_deref() {
            Some("image") => true,
            Some("video") => false,
            _ => return None,
        };
        let thread = command.thread.as_deref()?;
        let server_id = command.server_id.as_deref()?;
        let (source, created_at) = chat_message_source(expected, command, thread, server_id)?;
        let packet = chat_packet(command.packet.as_deref()?, expected, thread, server_id)?;
        let (main, thumb) = chat_media_plans(&packet, expected, thread, server_id, image)?;
        if !current() {
            return None;
        }
        let main_limit = if image {
            pictures::MAX_SOURCE as u64
        } else {
            NOTE_FILE_SIZE_LIMIT
        };
        let bytes = self
            .favorite_media_bytes(&main, main_limit, !image, authorized)
            .await?;
        if !current() {
            return None;
        }
        // The item's `datafmt`: the picture's real format, left out for a video.
        // `favorite_media_bytes` already rejected anything `saved_format` does
        // not recognise, so labelling a PNG or WebP as "jpg" here would only
        // misdescribe the stored file.
        let format = if image {
            pictures::saved_format(&bytes).ok()?.to_owned()
        } else {
            String::new()
        };
        // A thumbnail is optional: the official client sends the item without
        // one when it has none.
        let thumb = match thumb {
            Some(plan) => {
                self.favorite_media_bytes(&plan, CHAT_MEDIA_THUMB_LIMIT, false, authorized)
                    .await
            }
            None => None,
        };
        if !current() {
            return None;
        }
        let data_id = favorite_data_id(
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .ok()?
                .as_millis() as u64,
            u32::from_be_bytes(wechat_protocol::crypto::random::<4>().ok()?) & 0x7fff_ffff,
        );
        let file_type = if image {
            FavoriteFileType::Image
        } else {
            FavoriteFileType::Video
        };
        let mut files = vec![favorite_upload_file(bytes, &data_id, false)?];
        if let Some(thumb) = thumb {
            files.push(favorite_upload_file(thumb, &data_id, true)?);
        }
        let source_type = source.source_type().code();
        let source_ref = source.source_id();
        let checks: Vec<_> = files
            .iter()
            .map(|file| FavoriteFastUploadCheck {
                data_id: format!("{data_id}{}", u8::from(file.thumb)),
                digest: file.digest.clone(),
                source_type,
                source_id: source_ref.clone(),
            })
            .collect();
        // A check that fails for any other reason than authorization is treated
        // as "nothing found" and every file is uploaded; an ended session stops
        // the add before anything is uploaded.
        let found = match self.client.favorites_check_fast_upload(&checks).await {
            Ok(found) => found,
            Err(error) if is_session_rejected(&error) => return None,
            Err(_) => Vec::new(),
        };
        if !current() {
            return None;
        }
        let mut cdn_files = Vec::with_capacity(files.len());
        for (file, check) in files.iter().zip(checks.iter()) {
            if let Some(hit) = found
                .iter()
                .find(|result| result.data_id == check.data_id && result.found())
            {
                cdn_files.push(Some(FavoriteCdnFile {
                    url: hit.file_id.clone(),
                    key: hit.aes_key.clone(),
                    digest: file.digest.clone(),
                }));
                continue;
            }
            let uploaded = self
                .upload_favorite_file(file, file_type, current.clone())
                .await?;
            if !current() {
                return None;
            }
            cdn_files.push(Some(uploaded));
        }
        let mut cdn_files = cdn_files.into_iter();
        let data = cdn_files.next().flatten()?;
        let thumb = cdn_files.next().flatten();
        let media = FavoriteMediaContent {
            data_id,
            format,
            duration: if image {
                0
            } else {
                command.seconds.unwrap_or(0)
            },
            data: Some(data),
            thumb,
        };
        let content = if image {
            FavoriteMessageContent::Image(media)
        } else {
            FavoriteMessageContent::Video(media)
        };
        Some(FavoriteChatItem {
            source,
            content,
            created_at,
        })
    }

    /// Download one advertised favorite file and verify its plaintext.
    async fn favorite_media_bytes(
        &self,
        plan: &crate::attachments::DownloadPlan,
        limit: u64,
        video: bool,
        authorized: &Arc<AtomicBool>,
    ) -> Option<Vec<u8>> {
        use std::time::Duration;
        let download = match plan {
            crate::attachments::DownloadPlan::Cdn(descriptor) => self
                .read_cdn_media(descriptor, authorized.clone())
                .await
                .ok()?,
            crate::attachments::DownloadPlan::Tp(descriptor) => tokio::time::timeout(
                Duration::from_secs(60),
                wechat_protocol::media::fetch_tp_media_async(
                    descriptor,
                    self.transport.http.as_ref(),
                    &*self.transport.clock,
                    |_, _| Ok(()),
                ),
            )
            .await
            .ok()?
            .ok()?,
        };
        let (bytes, receipt) = download.into_parts();
        if !favorite_receipt_ok(&receipt, plan, limit) {
            return None;
        }
        let container = if video {
            wechat_media::inspect_video_container(&bytes).ok() == Some("video/mp4")
        } else {
            pictures::saved_format(&bytes).is_ok()
        };
        container.then_some(bytes)
    }

    /// Upload one plaintext file to the Favorites CDN.
    async fn upload_favorite_file(
        &self,
        file: &FavoriteUploadFile,
        file_type: FavoriteFileType,
        current: impl Fn() -> bool,
    ) -> Option<FavoriteCdnFile> {
        use std::time::Duration;
        let config = tokio::time::timeout(Duration::from_secs(15), self.client.cdn_config())
            .await
            .ok()?
            .ok()?;
        if !current() {
            return None;
        }
        let cdn = self.bind_cdn(config, Duration::from_secs(25)).ok()?;
        let prepared =
            PreparedFavoriteSource::from_bytes(&file.bytes, file_type, &file.key).ok()?;
        cdn.upload_favorite_source_async(&prepared, cdn.http.as_ref(), &*self.transport.clock)
            .await
            .ok()
    }

    /// Stage a single cloud page; no local checkpoint is advanced in this layer.
    pub(crate) async fn favorites_cloud_page(
        &self,
        expected: &str,
        cursor: &str,
        include_quota: bool,
        allowed: Arc<AtomicBool>,
        scope: Arc<AtomicBool>,
        scene_scope: Arc<AtomicBool>,
    ) -> Result<serde_json::Value, SessionError> {
        self.ensure_identity()?;
        if expected != self.expected_account {
            return Err(SessionError::AccountMismatch);
        }
        if cursor.len() > 10_924 {
            return Err(SessionError::InvalidPage);
        }
        let key = STANDARD
            .decode(cursor)
            .map_err(|_| SessionError::InvalidPage)?;
        let lease = self.client.account_lease().map_err(classify)?;
        let current = move || {
            lease.current()
                && allowed.load(Ordering::Acquire)
                && scope.load(Ordering::Acquire)
                && scene_scope.load(Ordering::Acquire)
        };
        if !current() {
            return Err(SessionError::Terminal);
        }
        let guard = current.clone();
        let page = wechat_ext_favorites::FavoritesRpcClient::new(&self.rpc)
            .favorites_delta_guarded(key, move || {
                anyhow::ensure!(guard(), "Favorite read scope ended");
                Ok(())
            })
            .await
            .map_err(classify)?;
        if !current() {
            return Err(SessionError::Terminal);
        }
        let read_current = current.clone();
        let rpc = self.rpc.clone();
        let mut details = hydrate_favorite_page_details(&page.changes, &current, move |ids| {
            let guard = read_current.clone();
            let rpc = rpc.clone();
            async move {
                wechat_ext_favorites::FavoritesRpcClient::new(&rpc)
                    .favorites_details_guarded(ids, move || {
                        anyhow::ensure!(guard(), "Favorite detail scope ended");
                        Ok(())
                    })
                    .await
            }
        })
        .await?;
        if !current() {
            return Err(SessionError::Terminal);
        }
        let mut labels = self.project_catalog(&details, current.clone()).await;
        if !current() {
            return Err(SessionError::Terminal);
        }
        let changes: Vec<_> = page
            .changes
            .into_iter()
            .map(|change| {
                let detail = details.remove(&change.id);
                let names = labels.remove(&change.id);
                let mut row = project(change, detail)?;
                if let Some(names) = names {
                    if row["tagIndexed"] == true {
                        row["tags"] = serde_json::json!(names);
                        row["tagIndexed"] = serde_json::json!(names.is_some().then_some(true));
                    }
                }
                Ok::<_, SessionError>(row)
            })
            .collect::<Result<_, _>>()?;
        // Fetch quota at most once per sync, not once per page. Missing
        // counters must not discard an otherwise valid delta/cursor.
        let quota = if include_quota && current() {
            self.rpc
                .run_guarded(
                    || {
                        anyhow::ensure!(current(), "Favorite info scope ended");
                        Ok(())
                    },
                    |client| async move { client.favorites_info().await },
                )
                .await
                .ok()
                .filter(|info| {
                    info.total_bytes > 0
                        && info.total_bytes <= i64::MAX as u64
                        && info.used_bytes <= i64::MAX as u64
                })
                .map(|info| serde_json::json!({"used":info.used_bytes, "total":info.total_bytes}))
        } else {
            None
        };
        if !current() {
            return Err(SessionError::Terminal);
        }
        let reply = serde_json::json!({
            "kind": "cloud_favorites_page", "account": self.expected_account, "cloudFavoritesPage": {
                "key": STANDARD.encode(page.next_key), "more": page.more, "changes": changes, "quota": quota,
            }
        });
        Ok(reply)
    }
}

fn source_id(operation: &str) -> Result<(String, u32), SessionError> {
    let nonce = u64::from_str_radix(&operation[..16], 16).map_err(|_| SessionError::InvalidPage)?;
    let created = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .ok()
        .and_then(|v| u32::try_from(v.as_secs()).ok())
        .ok_or(SessionError::InvalidPage)?;
    Ok((format!("{nonce}{created}"), created))
}

// The largest thumbnail a picture or video favorite carries.
const CHAT_MEDIA_THUMB_LIMIT: u64 = 512 * 1024;

/// How one chat favorite add ended, before it is turned into a reply.
enum ChatSubmit {
    Accepted(u32),
    Rejected,
    NotSubmitted,
    NeedsReview,
}

/// One plaintext file of a chat favorite, ready to upload or to name an
/// already-uploaded one.
struct FavoriteUploadFile {
    thumb: bool,
    bytes: Vec<u8>,
    key: String,
    digest: FavoriteFileDigest,
}

fn favorite_upload_file(bytes: Vec<u8>, data_id: &str, thumb: bool) -> Option<FavoriteUploadFile> {
    let digest = FavoriteFileDigest::of(&bytes).ok()?;
    let key = favorite_file_key(data_id, &digest.full_md5, thumb);
    Some(FavoriteUploadFile {
        thumb,
        bytes,
        key,
        digest,
    })
}

/// The message's server ID as the favorite records it: a canonical positive
/// decimal number, with a usable chat ID beside it.
fn chat_server_id(thread: &str, server_id: &str) -> Option<u64> {
    if thread.is_empty() || thread.len() > 4096 || thread.chars().any(char::is_control) {
        return None;
    }
    let id = server_id.parse::<u64>().ok()?;
    (id != 0 && id.to_string() == server_id).then_some(id)
}

/// Where a chat message came from and when, as a favorite records it.
fn chat_message_source(
    expected: &str,
    command: &CloudFavoriteWrite,
    thread: &str,
    server_id: &str,
) -> Option<(FavoriteMessageSource, u32)> {
    let server_id = chat_server_id(thread, server_id)?;
    let sender = command.sender.as_deref().unwrap_or_default();
    if sender.len() > 4096 || sender.chars().any(char::is_control) {
        return None;
    }
    let (from_user, to_user) = if command.outgoing.unwrap_or(false) {
        (expected.to_owned(), thread.to_owned())
    } else {
        (thread.to_owned(), expected.to_owned())
    };
    let real_sender = if is_group(thread) {
        sender.to_owned()
    } else {
        String::new()
    };
    let created_at = match command.created_at {
        Some(value) => value,
        None => wire::unix_time().ok()?,
    };
    Some((
        FavoriteMessageSource {
            from_user,
            to_user,
            real_sender,
            server_id,
            own_username: expected.to_owned(),
        },
        created_at,
    ))
}

/// A location pin favorite, once its place is valid.
fn chat_location_item(expected: &str, command: &CloudFavoriteWrite) -> Option<FavoriteChatItem> {
    let latitude = command.lat?;
    let longitude = command.lng?;
    if !latitude.is_finite()
        || !longitude.is_finite()
        || !(-90.0..=90.0).contains(&latitude)
        || !(-180.0..=180.0).contains(&longitude)
    {
        return None;
    }
    let thread = command.thread.as_deref()?;
    let server_id = command.server_id.as_deref()?;
    let (source, created_at) = chat_message_source(expected, command, thread, server_id)?;
    for text in [
        command.label.as_deref(),
        command.poiname.as_deref(),
        command.poiid.as_deref(),
    ]
    .into_iter()
    .flatten()
    {
        if text.len() > 4096 {
            return None;
        }
    }
    Some(FavoriteChatItem {
        source,
        content: FavoriteMessageContent::Location(FavoriteLocationContent {
            latitude,
            longitude,
            scale: command.scale.unwrap_or(0),
            label: command.label.clone().unwrap_or_default(),
            poi_name: command.poiname.clone().unwrap_or_default(),
            poi_id: command.poiid.clone().unwrap_or_default(),
        }),
        created_at,
    })
}

/// The message bytes of a picture or video favorite, once they decode and
/// belong to the named chat and message.
fn chat_packet(packet: &str, expected: &str, thread: &str, server_id: &str) -> Option<Vec<u8>> {
    chat_server_id(thread, server_id)?;
    let packet = STANDARD.decode(packet).ok()?;
    if packet.is_empty() || packet.len() > pictures::MAX_PACKET {
        return None;
    }
    let message = wire::decode_add_message(&packet, expected).ok()?;
    (message.peer == thread && message.server_message_id.as_deref() == Some(server_id))
        .then_some(packet)
}

/// The main file and, when the message advertises one, the thumbnail of a
/// picture or video favorite. No main file means the message cannot be saved.
fn chat_media_plans(
    packet: &[u8],
    expected: &str,
    thread: &str,
    server_id: &str,
    image: bool,
) -> Option<(
    crate::attachments::DownloadPlan,
    Option<crate::attachments::DownloadPlan>,
)> {
    if image {
        let variant = |which| pictures::plan_for(packet, expected, thread, server_id, which);
        let main = variant(pictures::Variant::Standard)
            .or_else(|| variant(pictures::Variant::Original))?;
        Some((main, variant(pictures::Variant::Thumbnail)))
    } else {
        let main = videos::plan_for(
            packet,
            expected,
            thread,
            server_id,
            videos::CopyKind::Standard,
        )?;
        Some((
            main,
            videos::poster_for(packet, expected, thread, server_id),
        ))
    }
}

/// Whether a finished download is the plaintext the plan advertised.
fn favorite_receipt_ok(
    receipt: &wechat_protocol::media::DownloadReceipt,
    plan: &crate::attachments::DownloadPlan,
    limit: u64,
) -> bool {
    let (quality, expected, md5) = match plan {
        crate::attachments::DownloadPlan::Cdn(descriptor) => (
            descriptor.quality,
            descriptor.expected_bytes,
            descriptor.expected_md5.as_deref(),
        ),
        crate::attachments::DownloadPlan::Tp(descriptor) => (
            descriptor.quality,
            descriptor.expected_bytes,
            descriptor.expected_md5.as_deref(),
        ),
    };
    receipt.requested_quality == quality
        && receipt
            .substituted_filetype
            .is_none_or(|kind| kind == quality.filetype())
        && receipt.advertised_size_matches != Some(false)
        && expected.is_none_or(|bytes| bytes == receipt.byte_length)
        && (1..=limit).contains(&receipt.byte_length)
        && !receipt.md5.is_empty()
        && receipt.sha256.len() == 64
        && md5.is_none_or(|value| value.eq_ignore_ascii_case(&receipt.md5))
}

fn tag_index_ids(targets: &[CloudFavoriteTagIndexTarget]) -> Option<Vec<u32>> {
    if !(1..=BATCH_LIMIT).contains(&targets.len()) {
        return None;
    }
    let ids: Vec<_> = targets.iter().map(|target| target.id).collect();
    (!ids.contains(&0) && ids.iter().collect::<std::collections::BTreeSet<_>>().len() == ids.len())
        .then_some(ids)
}

fn tag_index_entry(target: &CloudFavoriteTagIndexTarget, detail: &Detail) -> serde_json::Value {
    let inspected = target.id == detail.id
        && target.sequence > 0
        && detail.sequence == target.sequence
        && !detail.deleted;
    let doc = inspected
        .then(|| content::document(&detail.content))
        .flatten();
    let tags = doc.as_ref().and_then(|doc| tag_fields(doc.root_element()));
    let date = doc
        .as_ref()
        .and_then(|doc| favorite_creation_date(doc.root_element(), &detail.content));
    let (created_at, fallback) = FavoriteCreationDate::wire(date);
    let row = serde_json::json!({
        "id": target.id, "sequence": target.sequence, "inspected": inspected, "tags": tags,
        "createdAt": created_at,
        "creationIndexed": inspected.then_some(true),
        "dateFallsBackToUpdate": fallback,
    });
    row
}

/// Hydrate an authenticated delta without fetching a replacement delta. The
/// budget belongs to the whole page, not each group of details. The caller
/// must use the strict, authenticated 402 decoder and the same scope for
/// each read. Nothing is returned while any group is unconfirmed.
async fn hydrate_favorite_page_details<Read, Reply>(
    changes: &[Change],
    current: &impl Fn() -> bool,
    mut read: Read,
) -> Result<BTreeMap<u32, Detail>, SessionError>
where
    Read: FnMut(Vec<u32>) -> Reply,
    Reply: std::future::Future<Output = anyhow::Result<Vec<Detail>>>,
{
    let live = changes
        .iter()
        .filter(|change| !change.deleted)
        .collect::<Vec<_>>();
    let mut retry_available = true;
    let mut staged = BTreeMap::new();
    for batch in live.chunks(BATCH_LIMIT) {
        let ids = batch.iter().map(|change| change.id).collect::<Vec<_>>();
        loop {
            if !current() {
                return Err(SessionError::Terminal);
            }
            let result = read(ids.clone()).await;
            if !current() {
                return Err(SessionError::Terminal);
            }
            let rows = match result {
                Ok(rows) => rows,
                Err(error)
                    if retry_available
                        && error.downcast_ref::<TransportError>()
                            == Some(&TransportError::Timeout) =>
                {
                    retry_available = false;
                    continue;
                }
                Err(error) => return Err(classify(error)),
            };
            // The production decoder has already checked count and scope.
            // Prove the same entire set here before judging any sequence stale.
            let mut actual = BTreeMap::new();
            for detail in rows {
                if !ids.contains(&detail.id) || actual.insert(detail.id, detail).is_some() {
                    return Err(SessionError::InvalidPage);
                }
            }
            if actual.len() != ids.len() {
                return Err(SessionError::InvalidPage);
            }
            let stale = batch.iter().any(|change| {
                actual
                    .get(&change.id)
                    .is_some_and(|detail| detail.sequence != 0 && detail.sequence < change.sequence)
            });
            if stale {
                if !retry_available {
                    return Err(SessionError::InvalidPage);
                }
                retry_available = false;
                continue;
            }
            staged.extend(actual);
            break;
        }
    }
    Ok(staged)
}

fn project(change: Change, detail: Option<Detail>) -> Result<serde_json::Value, SessionError> {
    if change.deleted {
        let mut row = serde_json::json!({
            "id": change.id, "sequence": change.sequence, "type": change.kind,
            "updated": change.updated, "deleted": true, "title": "", "preview": "",
        });
        // Only a versioned deletion explicitly announced by FavSync may
        // resolve the pending deletion. A GET-hydrated tombstone below can
        // affect the inventory, but its sequence may include the live delta.
        if change.sequence > 0 {
            row["syncDeletion"] = serde_json::json!(true);
        }
        return Ok(row);
    }
    let detail = detail.ok_or(SessionError::InvalidPage)?;
    if change.id != detail.id || (detail.sequence != 0 && detail.sequence < change.sequence) {
        return Err(SessionError::InvalidPage);
    }
    let inspected = !detail.deleted && detail.sequence != 0;
    let FavoritePreview {
        title,
        preview,
        tags,
        date,
    } = if detail.deleted {
        FavoritePreview::default()
    } else {
        preview_fields(&detail.content, inspected)
    };
    let (created_at, fallback) = FavoriteCreationDate::wire(date);
    let row = serde_json::json!({
        "id": change.id,
        "sequence": detail.sequence.max(change.sequence),
        "type": change.kind,
        "updated": detail.updated.max(change.updated),
        "deleted": detail.deleted,
        "title": title,
        "preview": preview,
        "mediaSummary": assets::list_metadata(&detail,change.kind),
        "tags": tags,
        "tagIndexed": inspected.then_some(true),
        "createdAt": created_at,
        "creationIndexed": inspected.then_some(true),
        "dateFallsBackToUpdate": fallback,
    });
    Ok(row)
}

// Whole-XML replacement is supported only for a simple, self-created text
// favorite. Keep every unrelated subtree and attribute from the exact read.
struct PlainEdit<'a> {
    raw: &'a str,
    desc: std::ops::Range<usize>,
    version: std::ops::Range<usize>,
    original_version: u32,
}

fn plain_edit_shape<'a>(raw: &'a [u8], account: &str) -> Option<PlainEdit<'a>> {
    let raw = std::str::from_utf8(raw).ok()?;
    if raw.len() > 16_384 || !raw.starts_with("<favitem") {
        return None;
    }
    let doc = roxmltree::Document::parse_with_options(
        raw,
        roxmltree::ParsingOptions {
            allow_dtd: false,
            nodes_limit: 256,
            ..Default::default()
        },
    )
    .ok()?;
    let root = doc.root_element();
    if !root.has_tag_name("favitem") || root.attribute("type") != Some("1") {
        return None;
    }
    if !root.children().filter(|n| n.is_element()).all(|n| {
        matches!(
            n.tag_name().name(),
            "title" | "desc" | "source" | "taglist" | "tagidlist" | "deviceid"
        )
    }) {
        return None;
    }
    let one = |name| {
        let mut children = root.children().filter(|n| n.has_tag_name(name));
        let value = children.next()?;
        if children.next().is_some() {
            None
        } else {
            Some(value)
        }
    };
    let desc = one("desc")?;
    if desc.attributes().len() != 0 || !desc.children().all(|n| n.is_text()) {
        return None;
    }
    let source = one("source")?;
    if source.attribute("sourcetype") != Some("6")
        || source
            .children()
            .filter(|n| n.has_tag_name("fromusr"))
            .count()
            != 1
        || source
            .children()
            .find(|n| n.has_tag_name("fromusr"))
            .and_then(|n| n.text())
            != Some(account)
    {
        return None;
    }
    let version = root.attribute_node("version")?;
    let original_version = version
        .value()
        .parse::<u32>()
        .ok()
        .filter(|v| *v < u32::MAX)?;
    Some(PlainEdit {
        raw,
        desc: desc.range(),
        version: version.range_value(),
        original_version,
    })
}

fn edit_plain_text(raw: &[u8], account: &str, text: &str) -> Option<String> {
    if text.len() > 8192 || text.trim().is_empty() || !text.chars().all(|c| {
        matches!(c, '\t' | '\n' | '\r' | ' '..='\u{d7ff}' | '\u{e000}'..='\u{fffd}' | '\u{10000}'..='\u{10ffff}')
    }) { return None; }
    let plan = plain_edit_shape(raw, account)?;
    if plan.version.end > plan.desc.start {
        return None;
    }
    let text = text
        .replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;");
    let mut output = plan.raw.to_owned();
    output.replace_range(plan.desc, &format!("<desc>{text}</desc>"));
    output.replace_range(plan.version, &(plan.original_version + 1).to_string());
    (output.len() <= 32 * 1024).then_some(output)
}

fn detail_fields(raw: &[u8]) -> Option<(String, String, Option<Vec<String>>)> {
    let doc = roxmltree::Document::parse_with_options(
        std::str::from_utf8(raw).ok()?,
        roxmltree::ParsingOptions {
            allow_dtd: false,
            nodes_limit: 16_384,
            ..Default::default()
        },
    )
    .ok()?;
    let root = doc.root_element();
    if !root.has_tag_name("favitem") {
        return None;
    }
    let field = |name, limit| {
        root.children()
            .find(|n| n.has_tag_name(name))
            .and_then(|n| n.text())
            .map_or_else(String::new, |v| clean(v, limit))
    };
    Some((field("title", 256), field("desc", 8192), tag_fields(root)))
}

fn tag_fields(root: roxmltree::Node<'_, '_>) -> Option<Vec<String>> {
    // ID-only metadata does not prove that an item has no labels. Do not
    // index it as untagged, or let an editor overwrite unresolved labels.
    let ids_only = root.children().any(|node| {
        node.has_tag_name("tagidlist")
            && node.children().any(|child| {
                child.is_element() || child.text().is_some_and(|text| !text.trim().is_empty())
            })
    });
    let mut lists = root.children().filter(|n| n.has_tag_name("taglist"));
    match (lists.next(), lists.next()) {
        (None, None) => (!ids_only).then(Vec::new),
        (Some(list), None) => {
            let rows: Vec<Option<&str>> = list
                .children()
                .filter(|n| n.is_element())
                .map(|tag| {
                    if tag.has_tag_name("tag") && !tag.children().any(|n| n.is_element()) {
                        tag.text().filter(|s| {
                            !s.is_empty() && s.len() <= 80 && s.trim() == *s && clean(s, 80) == *s
                        })
                    } else {
                        None
                    }
                })
                .take(13)
                .collect();
            if rows.len() > 12 || (rows.is_empty() && ids_only) || rows.iter().any(Option::is_none)
            {
                None
            } else {
                Some(rows.into_iter().flatten().map(str::to_owned).collect())
            }
        }
        _ => None,
    }
}

#[derive(Debug, PartialEq, Eq)]
enum FavoriteCreationDate {
    Timestamp(u32),
    FallbackToUpdate,
}

impl FavoriteCreationDate {
    fn wire(date: Option<Self>) -> (Option<u32>, Option<bool>) {
        match date {
            Some(Self::Timestamp(seconds)) => (Some(seconds), None),
            Some(Self::FallbackToUpdate) => (None, Some(true)),
            None => (None, None),
        }
    }
}

/// Follow only the native item's own `source/createtime`. A missing or zero
/// timestamp in this canonical scope permits the caller's independent update
/// time; a malformed or ambiguous source does not. Never return source text.
fn favorite_creation_date(
    root: roxmltree::Node<'_, '_>,
    raw: &[u8],
) -> Option<FavoriteCreationDate> {
    let named =
        |node: roxmltree::Node<'_, '_>, name| node.is_element() && node.tag_name().name() == name;
    let alias_attribute = |node: roxmltree::Node<'_, '_>| {
        node.attributes()
            .any(|attribute| matches!(attribute.name(), "source" | "createtime"))
    };
    let vacant_text = |node: roxmltree::Node<'_, '_>| {
        node.children().all(|child| {
            !child.is_text()
                || child.text().is_some_and(|text| {
                    text.bytes()
                        .all(|b| matches!(b, b' ' | b'\t' | b'\n' | b'\r'))
                })
        })
    };
    if !named(root, "favitem")
        || root.tag_name().namespace().is_some()
        || !vacant_text(root)
        || alias_attribute(root)
    {
        return None;
    }
    let mut source = None;
    let mut date = None;
    // Namespaced aliases still conflict with a field in the same scope.
    // Provenance in a separate attachment is not the root item's date.
    for node in root.children().filter(roxmltree::Node::is_element) {
        if named(node, "createtime") {
            return None;
        }
        if named(node, "source") {
            if node.tag_name().namespace().is_some()
                || !vacant_text(node)
                || source.replace(node).is_some()
            {
                return None;
            }
            for field in node.descendants().filter(roxmltree::Node::is_element) {
                if alias_attribute(field) || (field != node && named(field, "source")) {
                    return None;
                }
                if named(field, "createtime")
                    && (field.parent() != Some(node)
                        || field.tag_name().namespace().is_some()
                        || date.replace(field).is_some())
                {
                    return None;
                }
            }
        }
    }
    if let Some(date) = date {
        let text = std::str::from_utf8(raw.get(date.range())?)
            .ok()?
            .strip_prefix("<createtime>")?
            .strip_suffix("</createtime>")?;
        let seconds = text.parse::<u32>().ok()?;
        if seconds.to_string() != text {
            return None;
        }
        if seconds != 0 {
            return Some(FavoriteCreationDate::Timestamp(seconds));
        }
    }
    // Without a positive root timestamp, do not turn unrecognized locations
    // or aliases into an apparent absence and enable the fallback.
    let unscoped_alias = root
        .children()
        .filter(roxmltree::Node::is_element)
        .any(|node| {
            Some(node) != source
                && node
                    .descendants()
                    .filter(roxmltree::Node::is_element)
                    .any(|field| {
                        named(field, "source")
                            || named(field, "createtime")
                            || alias_attribute(field)
                    })
        });
    (!unscoped_alias).then_some(FavoriteCreationDate::FallbackToUpdate)
}

#[derive(Debug, Default, PartialEq, Eq)]
struct FavoritePreview {
    title: String,
    preview: String,
    tags: Option<Vec<String>>,
    date: Option<FavoriteCreationDate>,
}

fn preview_fields(raw: &[u8], inspect_metadata: bool) -> FavoritePreview {
    let Some(doc) = content::document(raw) else {
        return Default::default();
    };
    let root = doc.root_element();
    FavoritePreview {
        title: content::display(root, "title", 256),
        preview: content::display(root, "desc", 1024),
        tags: inspect_metadata.then(|| tag_fields(root)).flatten(),
        date: inspect_metadata
            .then(|| favorite_creation_date(root, raw))
            .flatten(),
    }
}

fn clean(text: &str, bytes: usize) -> String {
    clean_untrimmed(text.trim(), bytes)
}

fn clean_untrimmed(text: &str, bytes: usize) -> String {
    let mut out = String::new();
    for ch in text.chars().filter(|c| {
        (!c.is_control() || matches!(c, '\n' | '\r' | '\t'))
            && !matches!(c, '\u{061c}' | '\u{200e}' | '\u{200f}' | '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}')
    }) {
        if out.len() + ch.len_utf8() > bytes { break; }
        out.push(ch);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn favorites_inline_save_issue_is_scoped_and_redacted() {
        for (inline, handed_off, result, expected) in [
            (true, true, Ok(NoteRegistration::Confirmed { id: 41 }), None),
            (
                true,
                true,
                Ok(NoteRegistration::AwaitingReadback { id: 41 }),
                Some("readback_unconfirmed"),
            ),
            (
                true,
                true,
                Ok(NoteRegistration::AwaitingReadback { id: 0 }),
                None,
            ),
            (
                true,
                false,
                Ok(NoteRegistration::AwaitingReadback { id: 41 }),
                None,
            ),
            (
                true,
                true,
                Err(wechat_ext_rpc::ExtensionServiceRejected::new(
                    wechat_ext_rpc::ExtensionService::Favorites,
                    -435,
                )
                .into()),
                Some("registration_refused"),
            ),
            (
                true,
                true,
                Err(
                    anyhow::Error::new(wechat_ext_rpc::ExtensionServiceRejected::new(
                        wechat_ext_rpc::ExtensionService::Favorites,
                        -399,
                    ))
                    .context("private-response"),
                ),
                Some("registration_resources_refused"),
            ),
            (
                true,
                true,
                Err(ServiceRejected::new(Service::NativeEnvelope, -399).into()),
                Some("registration_unconfirmed"),
            ),
            (
                true,
                true,
                Err(TransportError::Timeout.into()),
                Some("registration_unconfirmed"),
            ),
            (
                true,
                true,
                Err(anyhow::anyhow!("private-response")),
                Some("registration_unconfirmed"),
            ),
            (
                true,
                true,
                Err(anyhow::anyhow!("private-response").context(NativeRequestNotSubmitted)),
                None,
            ),
            (
                true,
                false,
                Err(wechat_ext_rpc::ExtensionServiceRejected::new(
                    wechat_ext_rpc::ExtensionService::Favorites,
                    -399,
                )
                .into()),
                None,
            ),
            (
                false,
                true,
                Err(wechat_ext_rpc::ExtensionServiceRejected::new(
                    wechat_ext_rpc::ExtensionService::Favorites,
                    -399,
                )
                .into()),
                None,
            ),
        ] {
            let issue = inline_save_issue(inline, handed_off, &result);
            let rendered = serde_json::json!(issue);
            assert_eq!(rendered, serde_json::json!(expected));
            assert_eq!(
                inline_save_rejection_code(issue, &result),
                match expected {
                    Some("registration_refused") => Some(-435),
                    Some("registration_resources_refused") => Some(-399),
                    _ => None,
                }
            );
            let bytes = rendered.to_string();
            assert!(
                !bytes.contains("private-response")
                    && !bytes.contains("-399")
                    && !bytes.contains("-435")
            );
        }
    }

    #[test]
    fn favorites_delete_batch_accepts_only_distinct_reviewed_ids_and_versions() {
        let parse = |targets| {
            serde_json::from_value::<CloudFavoriteWrite>(serde_json::json!({
                "kind":"delete_batch", "operation":"0123456789abcdef0123456789abcdef", "targets":targets
            }))
        };
        let row = |id, seq| serde_json::json!({"id":id,"sequence":seq});
        let two = serde_json::json!([row(4, 9), row(7, 12)]);
        let command = parse(two.clone()).unwrap();
        assert_eq!(delete_batch_targets(&command), Some(vec![(4, 9), (7, 12)]));
        let exact_limit: Vec<_> = (1..=BATCH_DELETE_LIMIT).map(|id| row(id, 6)).collect();
        assert_eq!(
            delete_batch_targets(&parse(exact_limit.into()).unwrap())
                .unwrap()
                .len(),
            BATCH_DELETE_LIMIT
        );
        for bad in [
            serde_json::json!([]),
            serde_json::json!([row(4, 9)]),
            serde_json::json!([row(4, 9), row(4, 10)]),
            serde_json::json!([row(7, 12), row(4, 9)]),
            serde_json::json!([row(0, 9), row(7, 12)]),
            serde_json::json!([row(4, 0), row(7, 12)]),
            (1..=BATCH_DELETE_LIMIT + 1)
                .map(|id| row(id, 6))
                .collect::<Vec<_>>()
                .into(),
        ] {
            assert!(delete_batch_targets(&parse(bad).unwrap()).is_none());
        }
        assert!(
            parse(serde_json::json!([{"id":4,"sequence":9,"selector":"all"},row(7,12)])).is_err()
        );
        let mixed = |kind: &str, extra: &str, value| {
            let mut command = serde_json::json!({"kind":kind,"operation":"0123456789abcdef0123456789abcdef","targets":two.clone()});
            command[extra] = value;
            serde_json::from_value::<CloudFavoriteWrite>(command).unwrap()
        };
        for (key, value) in [
            ("id", serde_json::json!(4)),
            ("sequence", serde_json::json!(9)),
            ("tags", serde_json::json!([])),
        ] {
            assert!(delete_batch_targets(&mixed("delete_batch", key, value)).is_none());
        }
        assert!(delete_batch_targets(&mixed("delete", "id", 4.into())).is_none());
    }

    #[test]
    fn favorites_add_tags_batch_requires_explicit_distinct_targets_and_append_values() {
        let base = serde_json::json!({"kind":"add_tags_batch", "operation":"0123456789abcdef0123456789abcdef",
            "targets":[{"id":8,"sequence":2},{"id":19,"sequence":4}], "tags":["旅行","发票 & 印章"]});
        let decode = |raw| serde_json::from_value::<CloudFavoriteWrite>(raw);
        let valid = decode(base.clone()).unwrap();
        assert_eq!(add_tags_batch_targets(&valid), Some(vec![(8, 2), (19, 4)]));
        assert!(delete_batch_targets(&valid).is_none());
        for (field, invalid) in [
            ("kind", serde_json::json!("tags")),
            ("id", serde_json::json!(8)),
            ("sequence", serde_json::json!(2)),
            (
                "targets",
                serde_json::json!([{"id":8,"sequence":2},{"id":8,"sequence":4}]),
            ),
            (
                "targets",
                serde_json::json!([{"id":8,"sequence":0},{"id":19,"sequence":4}]),
            ),
            ("tags", serde_json::json!([])),
            ("tags", serde_json::json!(["同", "同"])),
            ("tags", serde_json::json!([" 空格"])),
            ("tags", serde_json::json!(["标签，另一个"])),
            ("tags", serde_json::json!(["第一行\n第二行"])),
            ("tags", serde_json::json!(["中".repeat(27)])),
        ] {
            let mut raw = base.clone();
            raw[field] = invalid;
            assert!(
                add_tags_batch_targets(&decode(raw).unwrap()).is_none(),
                "{field}"
            );
        }
        let mut supplied_state = base;
        supplied_state["targets"][0]["oldTags"] = serde_json::json!(["unchecked"]);
        assert!(decode(supplied_state).is_err());
        assert_eq!(
            tag_batch_status(FavoriteTagBatchStatus::NeedsReview),
            "needs_review"
        );
    }

    #[test]
    fn favorites_text_edit_changes_only_body_and_version_on_exact_own_shape() {
        let raw = r#"<favitem type="1" version="9"><title>Keep</title><desc>old</desc><source sourcetype="6"><fromusr>owner</fromusr><sourceid>11</sourceid></source><taglist><tag>保留</tag></taglist></favitem>"#.as_bytes();
        let edit = edit_plain_text(raw, "owner", "A&B <🐈>").unwrap();
        assert!(edit.contains(r#"version="10""#));
        assert!(edit.contains("<desc>A&amp;B &lt;🐈&gt;</desc>"));
        assert!(edit.contains("<title>Keep</title>"));
        assert!(edit.contains("<sourceid>11</sourceid>"));
        assert_eq!(
            detail_fields(edit.as_bytes()).unwrap().2,
            Some(vec!["保留".into()])
        );
        assert!(edit_plain_text(raw, "another_owner", "changed").is_none());
        let rich = edit.replace("<title>Keep</title>", "<datalist/>");
        assert!(edit_plain_text(rich.as_bytes(), "owner", "changed").is_none());
    }

    #[tokio::test]
    async fn favorites_page_hydration_allows_only_one_identical_retry_for_the_entire_page() {
        use std::{
            cell::{Cell, RefCell},
            collections::VecDeque,
            future::ready,
        };

        let announced = (100..=100 + BATCH_LIMIT as u32)
            .map(|id| Change {
                id,
                kind: 1,
                sequence: 9,
                updated: 5,
                deleted: false,
            })
            .chain([Change {
                id: 199,
                kind: 1,
                sequence: 10,
                updated: 6,
                deleted: true,
            }])
            .collect::<Vec<_>>();
        let detail = |id, sequence, deleted| Detail {
            id,
            sequence,
            updated: 6,
            deleted,
            content: b"<favitem/>".to_vec(),
        };
        let first_ids = (100..100 + BATCH_LIMIT as u32).collect::<Vec<_>>();
        let tail_id = 100 + BATCH_LIMIT as u32;
        let fresh = || {
            first_ids
                .iter()
                .rev()
                .map(|id| detail(*id, 9, false))
                .collect::<Vec<_>>()
        };
        let stale = || {
            first_ids
                .iter()
                .map(|id| detail(*id, if *id == 100 { 8 } else { 9 }, false))
                .collect::<Vec<_>>()
        };
        let old_but_unversioned = || vec![detail(tail_id, 0, false)];
        let timeout =
            || anyhow::Error::new(TransportError::Timeout).context("offline read fixture");

        for (case, scripted, traces, failure) in [
            (
                "fresh",
                vec![Ok(fresh()), Ok(old_but_unversioned())],
                vec![first_ids.clone(), vec![tail_id]],
                None,
            ),
            (
                "stale then exact",
                vec![Ok(stale()), Ok(fresh()), Ok(old_but_unversioned())],
                vec![first_ids.clone(), first_ids.clone(), vec![tail_id]],
                None,
            ),
            (
                "timeout then exact",
                vec![Err(timeout()), Ok(fresh()), Ok(old_but_unversioned())],
                vec![first_ids.clone(), first_ids.clone(), vec![tail_id]],
                None,
            ),
            (
                "stale twice",
                vec![Ok(stale()), Ok(stale())],
                vec![first_ids.clone(), first_ids.clone()],
                Some(SessionError::InvalidPage),
            ),
            (
                "timeout twice",
                vec![Err(timeout()), Err(timeout())],
                vec![first_ids.clone(), first_ids.clone()],
                Some(SessionError::TransportUnavailable),
            ),
            (
                "second batch gets no third retry",
                vec![Ok(stale()), Ok(fresh()), Err(timeout())],
                vec![first_ids.clone(), first_ids.clone(), vec![tail_id]],
                Some(SessionError::TransportUnavailable),
            ),
            (
                "first attempt on later group can be retried",
                vec![
                    Ok(fresh()),
                    Err(timeout()),
                    Ok(vec![detail(tail_id, 10, true)]),
                ],
                vec![first_ids.clone(), vec![tail_id], vec![tail_id]],
                None,
            ),
            (
                "scope lost after stale result",
                vec![Ok(stale())],
                vec![first_ids.clone()],
                Some(SessionError::Terminal),
            ),
            (
                "scope lost during second reply",
                vec![Ok(stale()), Ok(fresh())],
                vec![first_ids.clone(), first_ids.clone()],
                Some(SessionError::Terminal),
            ),
        ] {
            let seen = RefCell::new(Vec::new());
            let replies = RefCell::new(VecDeque::from(scripted));
            let active = Cell::new(true);
            let result = hydrate_favorite_page_details(&announced, &|| active.get(), |ids| {
                let mut seen = seen.borrow_mut();
                seen.push(ids);
                let response = replies.borrow_mut().pop_front().expect("unexpected retry");
                if (case == "scope lost after stale result" && seen.len() == 1)
                    || (case == "scope lost during second reply" && seen.len() == 2)
                {
                    active.set(false);
                }
                ready(response)
            })
            .await;
            if let Some(failure) = failure {
                assert_eq!(result.err(), Some(failure), "{case}");
            } else {
                let staged = result.unwrap();
                assert_eq!(staged.len(), BATCH_LIMIT + 1, "{case}");
                assert!(staged.values().any(|detail| detail.sequence == 9), "{case}");
                assert!(!staged.contains_key(&199), "{case}"); // delta tombstone never fetched
                let tail = staged.get(&tail_id).unwrap();
                let verified_tombstone = case == "first attempt on later group can be retried";
                assert_eq!(tail.deleted, verified_tombstone);
                assert_eq!(tail.sequence, if verified_tombstone { 10 } else { 0 });
            }
            assert_eq!(*seen.borrow(), traces, "{case}");
            assert!(replies.borrow().is_empty(), "{case}");
        }
    }

    #[tokio::test]
    async fn favorites_page_hydration_never_retries_foreign_duplicate_missing_or_rejected_details()
    {
        use std::{
            cell::{Cell, RefCell},
            future::ready,
        };
        let announced = [42, 43].map(|id| Change {
            id,
            kind: 1,
            sequence: 9,
            updated: 1,
            deleted: false,
        });
        let row = |id| Detail {
            id,
            sequence: 1,
            updated: 1,
            deleted: false,
            content: vec![],
        };
        for (first, expected) in [
            (Ok(vec![row(42), row(44)]), SessionError::InvalidPage),
            (Ok(vec![row(42), row(42)]), SessionError::InvalidPage),
            (Ok(vec![row(42)]), SessionError::InvalidPage),
            (
                Err(wechat_ext_rpc::ExtensionServiceRejected::new(
                    wechat_ext_rpc::ExtensionService::Favorites,
                    -435,
                )
                .into()),
                SessionError::Rejected,
            ),
            (
                Err(TransportError::Interrupted.into()),
                SessionError::TransportUnavailable,
            ),
            (
                Err(anyhow::anyhow!("Malformed response mentioning timeout")),
                SessionError::Rejected,
            ),
        ] {
            let count = Cell::new(0);
            let reply = RefCell::new(Some(first));
            let result = hydrate_favorite_page_details(&announced, &|| true, |ids| {
                assert_eq!(ids, [42, 43]);
                count.set(count.get() + 1);
                ready(reply.borrow_mut().take().expect("unexpected retry"))
            })
            .await;
            assert_eq!(result.err(), Some(expected));
            assert_eq!(count.get(), 1);
        }
    }

    #[test]
    fn favorites_sync_deletion_proof_never_comes_from_detail_or_legacy_zero() {
        let change = Change {
            id: 7,
            kind: 1,
            sequence: 5,
            updated: 3,
            deleted: true,
        };
        let flagged = project(change.clone(), None).unwrap();
        assert_eq!(flagged["syncDeletion"], true);
        assert_eq!(flagged["sequence"], 5);
        let legacy = project(
            Change {
                sequence: 0,
                ..change.clone()
            },
            None,
        )
        .unwrap();
        assert_eq!(legacy["deleted"], true);
        assert!(legacy.get("syncDeletion").is_none());
        for sequence in [0, 6] {
            let hydrated = project(
                Change {
                    deleted: false,
                    ..change.clone()
                },
                Some(Detail {
                    id: 7,
                    sequence,
                    updated: 4,
                    deleted: true,
                    content: Vec::new(),
                }),
            )
            .unwrap();
            assert_eq!(hydrated["deleted"], true);
            assert_eq!(hydrated["sequence"], sequence.max(5));
            assert!(hydrated.get("syncDeletion").is_none());
        }
    }

    #[test]
    fn favorites_projection_retains_deletion_and_ignores_unrelated_xml() {
        let change = Change {
            id: 42,
            kind: 1,
            sequence: 7,
            updated: 50,
            deleted: false,
        };
        let detail = |id, sequence, deleted| {
            Detail {
            id, sequence, updated: 52, deleted,
            content: b"<favitem><title>A &amp; B</title><desc>hello</desc><dataList><desc>hidden</desc><key>private</key></dataList></favitem>".to_vec(),
        }
        };
        let projected = project(change.clone(), Some(detail(42, 8, false))).unwrap();
        assert_eq!(projected["title"], "A & B");
        assert_eq!(projected["preview"], "hello");
        assert!(!projected.to_string().contains("private"));
        assert!(project(change.clone(), Some(detail(43, 8, false))).is_err());
        assert!(project(change.clone(), Some(detail(42, 5, false))).is_err());
        let deleted = project(change.clone(), Some(detail(42, 8, true))).unwrap();
        assert_eq!(deleted["deleted"], true);
        assert_eq!(deleted["preview"], "");
        assert_eq!(
            project(
                Change {
                    deleted: true,
                    ..change
                },
                None
            )
            .unwrap()["deleted"],
            true
        );
        assert_eq!(
            preview_fields(
                b"<!DOCTYPE favitem [<!ENTITY x 'bad'>]><favitem><desc>&x;</desc></favitem>",
                true,
            ),
            Default::default()
        );
    }

    #[test]
    fn favorites_creation_date_projects_only_the_native_source_scalar_or_clear_fallback() {
        const SOURCE: &str = "never-disclose-source-identity";
        let change = Change {
            id: 42,
            kind: 18,
            sequence: 9,
            updated: 1_720_000_000,
            deleted: false,
        };
        let target = CloudFavoriteTagIndexTarget {
            id: 42,
            sequence: 9,
        };
        let detail = |raw: &str| Detail {
            id: 42,
            sequence: 9,
            updated: 1_720_000_002,
            deleted: false,
            content: raw.as_bytes().to_vec(),
        };
        let wrapped = |node: &str| {
            format!(
                r#"<favitem type="18"><source sourcetype="6" sourceid="{SOURCE}"><fromusr>private-owner-fixture</fromusr>{node}</source><desc>Summary 1650000040</desc></favitem>"#
            )
        };
        let cases = [
            (wrapped("<createtime>1650000000</createtime>"), Some(1_650_000_000u32), None),
            ("<favitem><source><createtime>1650000000</createtime></source><datalist><dataitem><source><createtime>1650000100</createtime></source></dataitem></datalist></favitem>".to_owned(), Some(1_650_000_000u32), None),
            (wrapped("<createtime>1650000000</createtime><node><createtime>1</createtime></node>"), None, None),
            (wrapped("<createtime>4294967295</createtime>"), Some(u32::MAX), None),
            (wrapped("<createtime>0</createtime>"), None, Some(true)),
            (wrapped(""), None, Some(true)),
            ("<favitem type='18'><desc>1650000000</desc><datalist><dataitem><srcmsgcreatetime>1234</srcmsgcreatetime></dataitem></datalist></favitem>".to_owned(), None, Some(true)),
            (wrapped("<createtime>00</createtime>"), None, None),
            (wrapped("<createtime>+1</createtime>"), None, None),
            (wrapped("<createtime> 1 </createtime>"), None, None),
            (wrapped("<createtime>4294967296</createtime>"), None, None),
            (wrapped("<createtime>２０４８</createtime>"), None, None),
            (wrapped("<createtime/>") , None, None),
            (wrapped("<createtime>&#48;</createtime>"), None, None),
            (wrapped("<createtime><![CDATA[0]]></createtime>"), None, None),
            (wrapped("<createtime>1<!--comment-->2</createtime>"), None, None),
            (wrapped("<createtime>0</createtime><createtime>1</createtime>"), None, None),
            (wrapped("<createtime>0</createtime><x:createtime xmlns:x='urn:foreign'>1</x:createtime>"), None, None),
            (wrapped("<node><createtime>0</createtime></node>"), None, None),
            (wrapped("<createtime hidden='1'>0</createtime>"), None, None),
            ("<favitem><createtime>0</createtime></favitem>".to_owned(), None, None),
            ("<favitem><source createtime='0'/></favitem>".to_owned(), None, None),
            ("<favitem><source>0</source></favitem>".to_owned(), None, None),
            ("<favitem><datalist><source><createtime>1</createtime></source></datalist></favitem>".to_owned(), None, None),
            ("<favitem><source/><source/></favitem>".to_owned(), None, None),
            ("<favitem><source/><nested><source/></nested></favitem>".to_owned(), None, None),
            ("<favitem><x:source xmlns:x='urn:foreign'/></favitem>".to_owned(), None, None),
            ("<x:favitem xmlns:x='urn:foreign'/>".to_owned(), None, None),
            ("<favitem".to_owned(), None, None),
        ];
        for (xml, created, fallback) in cases {
            let row = project(change.clone(), Some(detail(&xml))).unwrap();
            let index = tag_index_entry(&target, &detail(&xml));
            assert_eq!(row["updated"], 1_720_000_002);
            for result in [row, index] {
                assert_eq!(result["creationIndexed"], true, "{xml}");
                assert_eq!(result["createdAt"], serde_json::json!(created), "{xml}");
                assert_eq!(
                    result["dateFallsBackToUpdate"],
                    serde_json::json!(fallback),
                    "{xml}"
                );
                let wire = result.to_string();
                assert!(
                    !wire.contains(SOURCE)
                        && !wire.contains("private-owner-fixture")
                        && !wire.contains("createtime")
                );
            }
        }
    }

    #[test]
    fn favorites_creation_date_does_not_escape_the_verified_live_revision() {
        let change = Change {
            id: 42,
            kind: 18,
            sequence: 9,
            updated: 100,
            deleted: false,
        };
        let target = CloudFavoriteTagIndexTarget {
            id: 42,
            sequence: 9,
        };
        let detail = |id, sequence, deleted| Detail {
            id,
            sequence,
            deleted,
            updated: 101,
            content: b"<favitem><source><createtime>123456</createtime></source></favitem>"
                .to_vec(),
        };
        let no_date = |value: serde_json::Value| {
            for field in ["creationIndexed", "createdAt", "dateFallsBackToUpdate"] {
                assert!(value[field].is_null(), "{field}: {value}");
            }
        };
        no_date(project(change.clone(), Some(detail(42, 0, false))).unwrap());
        no_date(project(change.clone(), Some(detail(42, 9, true))).unwrap());
        no_date(
            project(
                Change {
                    deleted: true,
                    ..change.clone()
                },
                None,
            )
            .unwrap(),
        );
        for row in [
            detail(43, 9, false),
            detail(42, 0, false),
            detail(42, 8, false),
            detail(42, 10, false),
            detail(42, 9, true),
        ] {
            let result = tag_index_entry(&target, &row);
            assert_eq!(result["inspected"], false);
            no_date(result);
        }
        assert!(project(change.clone(), Some(detail(43, 9, false))).is_err());
        assert!(project(change.clone(), Some(detail(42, 8, false))).is_err());
        let newest = project(change, Some(detail(42, 10, false))).unwrap();
        assert_eq!(newest["sequence"], 10);
        assert_eq!(newest["createdAt"], 123456);
    }

    #[test]
    fn favorites_tag_index_projects_only_official_item_tags_and_exact_live_versions() {
        let tags = concat!(
            "<favitem><taglist><tag>计划 &amp; A</tag><tag>重要</tag></taglist>",
            "<datalist><dataitem><taglist><tag>unrelated</tag></taglist></dataitem></datalist>",
            "</favitem>"
        );
        let change = Change {
            id: 42,
            kind: 18,
            sequence: 7,
            updated: 50,
            deleted: false,
        };
        let detail = |sequence, deleted, body: &str| Detail {
            id: 42,
            sequence,
            updated: 50,
            deleted,
            content: body.as_bytes().to_vec(),
        };
        let expected = serde_json::json!(["计划 & A", "重要"]);
        let live = project(change.clone(), Some(detail(7, false, tags))).unwrap();
        assert_eq!(live["tagIndexed"], true);
        assert_eq!(live["tags"], expected);
        let unknown = project(change.clone(), Some(detail(0, false, tags))).unwrap();
        assert!(unknown["tags"].is_null() && unknown["tagIndexed"].is_null());
        let deleted = project(change, Some(detail(8, true, tags))).unwrap();
        assert!(deleted["tags"].is_null() && deleted["tagIndexed"].is_null());
        let target = CloudFavoriteTagIndexTarget {
            id: 42,
            sequence: 7,
        };
        let indexed = tag_index_entry(&target, &detail(7, false, tags));
        assert_eq!(indexed["inspected"], true);
        assert_eq!(indexed["tags"], expected);
        assert_eq!(
            tag_index_entry(&target, &detail(7, false, "<favitem/>"))["tags"],
            serde_json::json!([])
        );
        let malformed = tag_index_entry(
            &target,
            &detail(
                7,
                false,
                "<favitem><taglist><tag><x>not a label</x></tag></taglist></favitem>",
            ),
        );
        assert!(malformed["tags"].is_null() && malformed["inspected"] == true);
        for tag_meta in [
            "<tagidlist><tagid>123</tagid></tagidlist>",
            "<tagidlist><tagid>123</tagid></tagidlist><taglist/>",
            "<taglist/><taglist/>",
        ] {
            let body = format!("<favitem>{tag_meta}</favitem>");
            let unavailable = tag_index_entry(&target, &detail(7, false, &body));
            assert!(unavailable["tags"].is_null() && unavailable["inspected"] == true);
        }
        for item in [
            detail(8, false, tags),
            detail(6, false, tags),
            detail(0, false, tags),
            detail(7, true, tags),
        ] {
            let refused = tag_index_entry(&target, &item);
            assert!(refused["tags"].is_null() && refused["inspected"] == false);
            assert_eq!(refused["sequence"], 7);
        }
        assert_eq!(tag_index_ids(&[target]), Some(vec![42]));
        assert!(tag_index_ids(&[
            CloudFavoriteTagIndexTarget {
                id: 42,
                sequence: 7
            },
            CloudFavoriteTagIndexTarget {
                id: 42,
                sequence: 8
            },
        ])
        .is_none());
        assert!(tag_index_ids(&[CloudFavoriteTagIndexTarget { id: 0, sequence: 7 }]).is_none());
        assert!(tag_index_ids(&[]).is_none());
        let excessive: Vec<_> = (1..=BATCH_LIMIT as u32 + 1)
            .map(|id| CloudFavoriteTagIndexTarget { id, sequence: 7 })
            .collect();
        assert!(tag_index_ids(&excessive).is_none());
    }

    fn chat_write_request(fields: serde_json::Value) -> serde_json::Value {
        use serde_json::json;
        let mut base =
            json!({"operation":"00112233445566778899aabbccddeeff","kind":"save_location"});
        base.as_object_mut()
            .unwrap()
            .extend(fields.as_object().unwrap().clone());
        base
    }

    #[test]
    fn favorites_chat_write_fields_parse_beside_the_existing_ones() {
        use serde_json::json;
        let location: CloudFavoriteWrite = serde_json::from_value(chat_write_request(json!({
            "lat": 31.2304, "lng": 121.4737, "scale": 16, "label": "上海",
            "poiname": "人民广场", "poiid": "poi-1", "thread": "peer",
            "server_id": "17", "sender": "", "outgoing": false, "created_at": 50,
        })))
        .unwrap();
        assert_eq!(location.kind, "save_location");
        assert_eq!(location.lat, Some(31.2304));
        assert_eq!(location.poiname.as_deref(), Some("人民广场"));
        assert_eq!(location.created_at, Some(50));
        assert!(location.media_kind.is_none() && location.packet.is_none());

        let media: CloudFavoriteWrite = serde_json::from_value(chat_write_request(json!({
            "kind": "save_chat_media", "media_kind": "video", "thread": "peer",
            "server_id": "31", "packet": "AA==", "seconds": 8,
        })))
        .unwrap();
        assert_eq!(media.media_kind.as_deref(), Some("video"));
        assert_eq!(media.seconds, Some(8));

        // The existing shapes still parse unchanged.
        let text: CloudFavoriteWrite = serde_json::from_value(json!({
            "operation":"00112233445566778899aabbccddeeff","kind":"save_text","text":"hi",
        }))
        .unwrap();
        assert_eq!(text.text.as_deref(), Some("hi"));
        assert!(text.lat.is_none() && text.thread.is_none());
        // An unknown field is still refused.
        assert!(
            serde_json::from_value::<CloudFavoriteWrite>(chat_write_request(json!({
                "lat": 1.0, "extra": 1,
            })))
            .is_err()
        );
    }

    #[test]
    fn favorites_save_location_validates_place_and_message_identity() {
        use serde_json::json;
        let command = |fields: serde_json::Value| -> CloudFavoriteWrite {
            serde_json::from_value(chat_write_request(fields)).unwrap()
        };
        let valid = command(json!({
            "lat": 31.2304, "lng": 121.4737, "scale": 16, "label": "上海",
            "poiname": "人民广场", "poiid": "poi-1", "thread": "peer",
            "server_id": "17", "created_at": 50,
        }));
        let item = chat_location_item("self", &valid).unwrap();
        assert_eq!(item.source.from_user, "peer");
        assert_eq!(item.source.to_user, "self");
        assert_eq!(item.source.real_sender, "");
        assert_eq!(item.source.server_id, 17);
        assert_eq!(item.created_at, 50);
        // Received in a one-to-one chat: the recipient is the account, so the
        // source ID is the bare server ID.
        assert_eq!(item.source.source_id(), "17");
        assert_eq!(item.item_type(), 6);

        // Sent by the account itself, and in a group, where the member is sent.
        let outgoing = command(json!({
            "lat": 0.0, "lng": 0.0, "thread": "peer", "server_id": "17",
            "outgoing": true, "created_at": 50,
        }));
        let item = chat_location_item("self", &outgoing).unwrap();
        assert_eq!(item.source.from_user, "self");
        assert_eq!(item.source.to_user, "peer");
        assert_eq!(item.source.chat_names(), ("peer", "self"));
        let group = command(json!({
            "lat": 0.0, "lng": 0.0, "thread": "123@chatroom", "server_id": "17",
            "sender": "member", "created_at": 50,
        }));
        let item = chat_location_item("self", &group).unwrap();
        assert_eq!(item.source.real_sender, "member");
        assert_eq!(item.source.source_type().code(), 22);
        assert_eq!(item.source.source_id(), "17");

        for fields in [
            json!({"lat": 91.0, "lng": 0.0, "thread": "peer", "server_id": "17"}),
            json!({"lat": 0.0, "lng": -181.0, "thread": "peer", "server_id": "17"}),
            json!({"lat": 0.0, "lng": 0.0, "thread": "peer", "server_id": "0"}),
            json!({"lat": 0.0, "lng": 0.0, "thread": "peer", "server_id": "017"}),
            json!({"lat": 0.0, "lng": 0.0, "thread": "peer", "server_id": "-1"}),
            json!({"lat": 0.0, "lng": 0.0, "thread": "", "server_id": "17"}),
            json!({"lat": 0.0, "lng": 0.0, "server_id": "17"}),
            json!({"lng": 0.0, "thread": "peer", "server_id": "17"}),
            json!({"lat": 0.0, "lng": 0.0, "thread": "peer", "server_id": "17",
                "label": "x".repeat(4097)}),
        ] {
            assert!(
                chat_location_item("self", &command(fields.clone())).is_none(),
                "{fields}"
            );
        }
        // A non-finite coordinate never becomes a place.
        let infinite = command(json!({
            "lat": 0.0, "lng": 0.0, "thread": "peer", "server_id": "17",
        }));
        let mut infinite = infinite;
        infinite.lat = Some(f64::NAN);
        assert!(chat_location_item("self", &infinite).is_none());
    }

    #[test]
    fn favorites_save_location_xml_is_a_location_favorite() {
        use serde_json::json;
        let command: CloudFavoriteWrite = serde_json::from_value(chat_write_request(json!({
            "lat": 31.2304, "lng": 121.4737, "scale": 16, "label": "上海",
            "poiname": "人民广场", "poiid": "poi-1", "thread": "peer",
            "server_id": "17", "created_at": 50,
        })))
        .unwrap();
        let item = chat_location_item("self", &command).unwrap();
        let xml = item.xml().unwrap();
        assert!(xml.starts_with("<favitem type=\"6\">"), "{xml}");
        assert!(
            xml.contains("<source sourcetype=\"21\" sourceid=\"17\">"),
            "{xml}"
        );
        assert!(xml.contains("<fromusr>peer</fromusr>"), "{xml}");
        assert!(xml.contains("<msgid>17</msgid>"), "{xml}");
        assert!(xml.contains("<createtime>50</createtime>"), "{xml}");
        // The official writer prints coordinates at full precision.
        assert!(xml.contains("<locitem><lng>121.4736"), "{xml}");
        assert!(xml.contains("<lat>31.2303"), "{xml}");
        assert!(xml.contains("<scale>16</scale>"), "{xml}");
        assert!(xml.contains("<poiname>人民广场</poiname>"), "{xml}");
        assert!(!xml.contains("<dataitem"), "{xml}");
    }

    #[test]
    fn favorites_save_chat_media_requires_packet_bound_to_named_message() {
        let image = crate::fixture_message_kind(
            "peer",
            "self",
            "<msg><img cdnmidimgurl=\"opaque-image-id\" aeskey=\"000102030405060708090a0b0c0d0e0f\" length=\"1200\"/></msg>",
            17,
            50,
            3,
        );
        let encoded = STANDARD.encode(&image);
        assert!(chat_packet(&encoded, "self", "peer", "17").is_some());
        for (packet, account, thread, id) in [
            (encoded.clone(), "self", "other", "17"),
            (encoded.clone(), "self", "peer", "18"),
            (encoded.clone(), "other", "peer", "17"),
            ("not-base64".to_owned(), "self", "peer", "17"),
            (String::new(), "self", "peer", "17"),
            (
                STANDARD.encode(vec![0x08; pictures::MAX_PACKET + 1]),
                "self",
                "peer",
                "17",
            ),
            (encoded.clone(), "self", "peer", "017"),
        ] {
            assert!(
                chat_packet(&packet, account, thread, id).is_none(),
                "{account} {thread} {id}"
            );
        }
    }

    #[test]
    fn favorites_save_chat_media_picks_main_file_and_optional_thumbnail() {
        let image = crate::fixture_message_kind(
            "peer",
            "self",
            "<msg><img cdnmidimgurl=\"opaque-image-id\" aeskey=\"000102030405060708090a0b0c0d0e0f\" length=\"1200\" cdnthumburl=\"thumb-id\" cdnthumbaeskey=\"000102030405060708090a0b0c0d0e0f\" cdnthumblength=\"300\"/></msg>",
            17,
            50,
            3,
        );
        let (main, thumb) = chat_media_plans(&image, "self", "peer", "17", true).unwrap();
        assert!(matches!(main, crate::attachments::DownloadPlan::Cdn(ref d)
                if d.quality == wechat_protocol::media::MediaQuality::Standard && d.expected_bytes == Some(1200)));
        assert!(matches!(
            thumb,
            Some(crate::attachments::DownloadPlan::Cdn(ref d))
                if d.quality == wechat_protocol::media::MediaQuality::Thumbnail && d.expected_bytes == Some(300)
        ));
        // No advertised thumbnail: the item is still saved.
        let bare = crate::fixture_message_kind(
            "peer",
            "self",
            "<msg><img cdnmidimgurl=\"opaque-image-id\" aeskey=\"000102030405060708090a0b0c0d0e0f\" length=\"1200\"/></msg>",
            17,
            50,
            3,
        );
        assert!(chat_media_plans(&bare, "self", "peer", "17", true)
            .unwrap()
            .1
            .is_none());

        let video = crate::fixture_message_kind(
            "peer",
            "self",
            "<msg><videomsg playlength='8' cdnvideourl='standard-1' length='200' aeskey='01010101010101010101010101010101' cdnthumburl='thumb-1' cdnthumbaeskey='02020202020202020202020202020202' cdnthumblength='120'/></msg>",
            31,
            100,
            43,
        );
        let (main, thumb) = chat_media_plans(&video, "self", "peer", "31", false).unwrap();
        assert!(matches!(
            main,
            crate::attachments::DownloadPlan::Cdn(ref d)
                if d.quality == wechat_protocol::media::MediaQuality::Video
        ));
        assert!(matches!(
            thumb,
            Some(crate::attachments::DownloadPlan::Cdn(ref d))
                if d.quality == wechat_protocol::media::MediaQuality::Thumbnail
        ));
        // Another chat or message has no main file, so nothing is saved.
        assert!(chat_media_plans(&image, "self", "other", "17", true).is_none());
        assert!(chat_media_plans(&image, "self", "peer", "18", true).is_none());
        assert!(chat_media_plans(&video, "self", "peer", "17", false).is_none());
    }

    #[test]
    fn favorites_media_receipt_requires_the_advertised_plaintext() {
        use wechat_protocol::media::{DownloadReceipt, MediaDescriptor, MediaQuality};
        let plan = crate::attachments::DownloadPlan::Cdn(MediaDescriptor {
            file_id: "opaque".into(),
            aes_key: vec![0; 16],
            quality: MediaQuality::Thumbnail,
            expected_bytes: Some(300),
            expected_md5: Some("d41d8cd98f00b204e9800998ecf8427e".into()),
            strict_size: false,
            expires_at: None,
        });
        let receipt = |quality, bytes, md5: &str| DownloadReceipt {
            byte_length: bytes,
            requested_quality: quality,
            substituted_filetype: None,
            picture_format: None,
            md5: md5.into(),
            sha256: "a".repeat(64),
            advertised_size_matches: Some(true),
        };
        assert!(favorite_receipt_ok(
            &receipt(
                MediaQuality::Thumbnail,
                300,
                "d41d8cd98f00b204e9800998ecf8427e"
            ),
            &plan,
            CHAT_MEDIA_THUMB_LIMIT
        ));
        for (quality, bytes, md5) in [
            (
                MediaQuality::Standard,
                300,
                "d41d8cd98f00b204e9800998ecf8427e",
            ),
            (
                MediaQuality::Thumbnail,
                299,
                "d41d8cd98f00b204e9800998ecf8427e",
            ),
            (
                MediaQuality::Thumbnail,
                300,
                "00000000000000000000000000000000",
            ),
            (MediaQuality::Thumbnail, 300, ""),
        ] {
            assert!(!favorite_receipt_ok(
                &receipt(quality, bytes, md5),
                &plan,
                CHAT_MEDIA_THUMB_LIMIT
            ));
        }
        // A plan with no advertised size accepts what the receipt reports.
        let free =
            crate::attachments::DownloadPlan::Tp(wechat_protocol::media::TpMediaDescriptor {
                url: "https://example.invalid/thumb".into(),
                auth_key: "token".into(),
                aes_key: vec![0; 16],
                quality: MediaQuality::Thumbnail,
                expected_bytes: None,
                expected_md5: None,
                strict_size: false,
                expires_at: None,
            });
        assert!(favorite_receipt_ok(
            &receipt(
                MediaQuality::Thumbnail,
                12,
                "d41d8cd98f00b204e9800998ecf8427e"
            ),
            &free,
            CHAT_MEDIA_THUMB_LIMIT
        ));
        assert!(!favorite_receipt_ok(
            &receipt(
                MediaQuality::Thumbnail,
                CHAT_MEDIA_THUMB_LIMIT + 1,
                "d41d8cd98f00b204e9800998ecf8427e"
            ),
            &free,
            CHAT_MEDIA_THUMB_LIMIT
        ));
        assert!(!favorite_receipt_ok(
            &receipt(
                MediaQuality::Thumbnail,
                0,
                "d41d8cd98f00b204e9800998ecf8427e"
            ),
            &free,
            CHAT_MEDIA_THUMB_LIMIT
        ));
    }

    #[test]
    fn favorites_media_file_keys_separate_data_and_thumbnail() {
        let bytes = b"favorite plaintext".to_vec();
        let data = favorite_upload_file(bytes.clone(), "data-id", false).unwrap();
        let thumb = favorite_upload_file(bytes.clone(), "data-id", true).unwrap();
        assert_ne!(data.key, thumb.key);
        assert_eq!(data.digest, thumb.digest);
        assert_eq!(
            data.digest.full_md5,
            hex::encode(wechat_protocol::crypto::md5(&bytes))
        );
        assert_eq!(data.digest.size, bytes.len() as u32);
        assert_eq!(
            data.key,
            favorite_file_key("data-id", &data.digest.full_md5, false)
        );
        assert_eq!(
            thumb.key,
            favorite_file_key("data-id", &thumb.digest.full_md5, true)
        );
        assert!(favorite_upload_file(Vec::new(), "data-id", false).is_none());
    }
}
