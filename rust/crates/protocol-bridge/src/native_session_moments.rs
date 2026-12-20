use super::*;

#[cfg(test)]
#[path = "native_session_moments_tests.rs"]
mod tests;

// A rejection is neither a deletion receipt nor permission to repeat a write.
fn moments_rejection(error: &anyhow::Error) -> Option<i32> {
    if let Some(rejected) = wechat_protocol::ServiceRejected::find(error) {
        return (rejected.service == wechat_protocol::Service::Moments).then_some(rejected.code);
    }
    wechat_ext_rpc::ExtensionServiceRejected::find(error)
        .filter(|r| r.service == wechat_ext_rpc::ExtensionService::Moments)
        .map(|r| r.code)
}

// Only the authenticated, pinned direct transport has the required SNS TLS
// capability. Explicit iOS wire options never fall through to the standard path.
fn standard_moments_upload(intent: &crate::moments::PublishIntent, direct: bool) -> bool {
    direct
        && matches!(
            intent.media_kind.as_str(),
            "images" | "photo_article" | "video"
        )
        && intent.cdn_rsa_key.is_none()
        && intent.upload_scene.is_none()
        && intent.upload_file_type.is_none()
        && intent.header_selector.is_none()
        && !intent.file_encrypted
}

impl NativeSession {
    pub(crate) fn prepare_moments_media(
        &self,
        input: &crate::moments_media::Input,
    ) -> Result<crate::moments_media::Job, SessionError> {
        self.ensure_identity()?;
        if input.account != self.expected_account {
            return Err(SessionError::AccountMismatch);
        }
        let id = input
            .post
            .parse::<u64>()
            .map_err(|_| SessionError::InvalidPage)?;
        let post = self
            .moments
            .get_post(id)
            .filter(|p| p.id == input.post && crate::moments::State::version(p) == input.version)
            .ok_or(SessionError::InvalidPage)?;
        if let Some(ci) = input.comment_index {
            let comment = post
                .comments
                .get(ci as usize)
                .ok_or(SessionError::MediaNoSource)?;
            return match input.comment_kind.as_deref() {
                Some("image") => {
                    let img = comment
                        .images
                        .iter()
                        .find(|m| m.index == input.index)
                        .ok_or(SessionError::MediaNoSource)?;
                    let source = img
                        .material(input.preview)
                        .ok_or(SessionError::MediaNoSource)?;
                    Ok(crate::moments_media::Job::new(
                        source.clone(),
                        input.preview,
                        self.client.account_lease().map_err(classify)?,
                        self.moments_http_profile.clone(),
                    ))
                }
                Some("emoji") => {
                    let emoji = comment
                        .emojis
                        .iter()
                        .find(|e| e.index == input.index)
                        .ok_or(SessionError::MediaNoSource)?;
                    if !emoji.available {
                        return Err(SessionError::MediaNoSource);
                    }
                    Ok(crate::moments_media::Job::comment_emoji(
                        emoji.clone(),
                        self.client.clone(),
                        self.transport.http.clone(),
                        self.client.account_lease().map_err(classify)?,
                        self.moments_http_profile.clone(),
                    ))
                }
                _ => Err(SessionError::InvalidPage),
            };
        }
        if input.comment_kind.is_some() {
            return Err(SessionError::InvalidPage);
        }
        let media = post
            .media
            .iter()
            .find(|m| m.index == input.index)
            .ok_or(SessionError::MediaNoSource)?;
        if !input.preview {
            if let Some(channels) = media.channels_post() {
                return Ok(crate::moments_media::Job::channels(
                    self.channel_tickets.clone(),
                    channels.clone(),
                    self.client.clone(),
                    self.rpc.clone(),
                    self.transport.clone(),
                    self.client.account_lease().map_err(classify)?,
                    self.moments_http_profile.clone(),
                ));
            }
        }
        let source = media
            .material(input.preview)
            .ok_or(SessionError::MediaNoSource)?;
        let mut job = crate::moments_media::Job::new(
            source.clone(),
            input.preview,
            self.client.account_lease().map_err(classify)?,
            self.moments_http_profile.clone(),
        );
        if input.preview {
            if let Some(thumb_src) = media.video_thumb_source() {
                job = job.with_sns_cdn(
                    thumb_src,
                    wechat_protocol::moments::SnsDownloadTarget::VideoThumb,
                    self.rpc.clone(),
                    self.transport.clone(),
                    self.direct_cdn.clone(),
                );
            }
        } else if let Some(video_src) = media.video_range_source() {
            job = job.with_sns_cdn(
                video_src,
                wechat_protocol::moments::SnsDownloadTarget::Video,
                self.rpc.clone(),
                self.transport.clone(),
                self.direct_cdn.clone(),
            );
        }
        Ok(job)
    }

    pub(crate) fn moments_account(&self) -> &str {
        &self.expected_account
    }
    pub(crate) fn moments_record(&self, id: &str) -> Result<Vec<u8>, SessionError> {
        self.ensure_identity()?;
        let value = if id == "cursor" {
            serde_json::json!({"schema":1,"account":self.expected_account,"id":id,
                "max":self.moments.cursor.max_id,"md5":self.moments.cursor.md5})
        } else {
            let key = id.parse::<u64>().map_err(|_| SessionError::InvalidPage)?;
            let post = self
                .moments
                .get_post(key)
                .filter(|p| p.id == id)
                .ok_or(SessionError::InvalidPage)?;
            serde_json::json!({"schema":2,"account":self.expected_account,"id":id,"raw":base64::Engine::encode(&base64::engine::general_purpose::STANDARD, &post.raw),
                "delete_accepted": self.moments.delete_accepted.contains(&key),
                "remote_deleted": post.delete_flag != 0 || self.moments.remote_deleted.contains(&key)})
        };
        let bytes = serde_json::to_vec(&value).map_err(|_| SessionError::InvalidPage)?;
        if bytes.len() > 1024 * 1024 {
            return Err(SessionError::MediaLimit);
        }
        Ok(bytes)
    }
    pub(crate) fn moments_forget(&mut self, id: &str) -> Result<serde_json::Value, SessionError> {
        self.ensure_identity()?;
        let key = id.parse::<u64>().map_err(|_| SessionError::InvalidPage)?;
        if key == 0 || key.to_string() != id {
            return Err(SessionError::InvalidPage);
        }
        self.moments.remove_post(key);
        Ok(serde_json::json!({
            "kind": "moments_snapshot",
            "account": self.expected_account,
            "moments": self.moments.view(&self.expected_account),
        }))
    }
    pub(crate) fn restore_moments_record(
        &mut self,
        id: &str,
        bytes: &[u8],
    ) -> Result<Option<serde_json::Value>, SessionError> {
        self.ensure_identity()?;
        if bytes.len() > 1024 * 1024 {
            return Err(SessionError::MediaLimit);
        }
        let value: serde_json::Value =
            serde_json::from_slice(bytes).map_err(|_| SessionError::InvalidPage)?;
        let schema = value["schema"].as_u64().unwrap_or(0);
        let valid_schema = if id == "cursor" {
            schema == 1
        } else {
            schema == 1 || schema == 2
        };
        if !valid_schema || value["account"] != self.expected_account || value["id"] != id {
            return Err(SessionError::InvalidPage);
        }
        if id == "cursor" {
            let max = value["max"].as_u64().ok_or(SessionError::InvalidPage)?;
            let md5 = value["md5"]
                .as_str()
                .filter(|s| s.len() <= 4096)
                .ok_or(SessionError::InvalidPage)?;
            self.moments.cursor.max_id = max;
            self.moments.cursor.md5 = md5.into();
            self.moments.restored_cursor = true;
            self.moments.can_load_more = false; // Fresh foreground read must establish new inner sessions.
            Ok(None)
        } else {
            let encoded = value["raw"].as_str().ok_or(SessionError::InvalidPage)?;
            let raw = base64::Engine::decode(&base64::engine::general_purpose::STANDARD, encoded)
                .map_err(|_| SessionError::InvalidPage)?;
            let post = wechat_ext_moments::decode_post(&raw, &self.expected_account)
                .map_err(|_| SessionError::InvalidPage)?;
            let delete_accepted = match value.get("delete_accepted") {
                None => false,
                Some(serde_json::Value::Bool(value)) => *value,
                _ => return Err(SessionError::InvalidPage),
            };
            let remote_deleted = match value.get("remote_deleted") {
                None => false,
                Some(serde_json::Value::Bool(value)) => *value,
                _ => return Err(SessionError::InvalidPage),
            };
            if post.id != id || (delete_accepted && post.publisher != self.expected_account) {
                return Err(SessionError::InvalidPage);
            }
            // Legacy schema 1 records may carry remote_deleted=true from the
            // old field-16 (ExtFlag) misread; recompute from decoded bytes.
            let is_remote_deleted = if schema < 2 {
                post.delete_flag != 0
            } else {
                remote_deleted || post.delete_flag != 0
            };
            let mut candidate = self.moments.clone();
            let key = id.parse::<u64>().map_err(|_| SessionError::InvalidPage)?;
            if !candidate.update_post(post)
                || (delete_accepted && !candidate.mark_delete_accepted(key, &self.expected_account))
                || (is_remote_deleted && !candidate.mark_remote_deleted(key))
            {
                return Err(SessionError::InvalidPage);
            }
            let view = candidate.get_post(key).map(|p| candidate.view_post(p));
            self.moments = candidate;
            Ok(view)
        }
    }

    pub(crate) fn moment_raw_xml(&self, post_id: &str) -> Result<serde_json::Value, SessionError> {
        self.ensure_identity()?;
        let key = post_id
            .parse::<u64>()
            .map_err(|_| SessionError::InvalidPage)?;
        let raw_xml = self
            .moments
            .get_post(key)
            .and_then(|post| wechat_ext_moments::extract_raw_timeline_xml(&post.raw));
        Ok(serde_json::json!({
            "kind": "moment_raw_xml",
            "account": self.expected_account,
            "rawXML": raw_xml,
        }))
    }

    pub(crate) async fn moments_feed(
        &mut self,
        mode: &str,
        allowed: Arc<AtomicBool>,
        scope: Arc<AtomicBool>,
        scene_scope: Arc<AtomicBool>,
    ) -> Result<serde_json::Value, SessionError> {
        self.ensure_identity()?;
        let lease = self.client.account_lease().map_err(classify)?;
        let guard_allowed = allowed.clone();
        let guard_scope = scope.clone();
        let guard_scene = scene_scope.clone();
        let current = move || {
            lease.current()
                && guard_allowed.load(Ordering::Acquire)
                && guard_scope.load(Ordering::Acquire)
                && guard_scene.load(Ordering::Acquire)
        };
        if !current() {
            return Err(SessionError::Terminal);
        }
        let mode = crate::moments::ReadMode::parse(mode).ok_or(SessionError::InvalidPage)?;
        let cursor = self
            .moments
            .request_cursor(mode)
            .ok_or(SessionError::InvalidPage)?;
        let guard = current.clone();
        // This mobile host implements no optional advertising library integration.
        // It supplies its own base feature profile, never another client's union code.
        let page = wechat_ext_moments::MomentsRpcClient::new(&self.rpc)
            .moments_timeline_guarded(cursor, crate::moments::AD_REQUEST_JSON.into(), move || {
                anyhow::ensure!(guard(), "Moments scope ended");
                Ok(())
            })
            .await;
        if !current() {
            return Err(SessionError::Terminal);
        }
        self.ensure_identity()?;
        let page = match page {
            Ok(page) => page,
            Err(error) => {
                if let Some(code) = moments_rejection(&error) {
                    return Ok(
                        serde_json::json!({"kind":"moments_error","account":self.expected_account,
                        "momentsReadError":{"reason":"service_rejected","code":code}}),
                    );
                }
                return Err(classify(error));
            }
        };
        match self.moments.apply_page(mode, page) {
            Ok(()) | Err(crate::moments::PageError::Limit) => {}
            Err(crate::moments::PageError::Invalid) => return Err(SessionError::InvalidPage),
        }
        let own_deleted: Vec<u64> = self
            .moments
            .remote_deleted
            .iter()
            .copied()
            .filter(|id| {
                self.moments
                    .posts
                    .get(id)
                    .is_some_and(|p| p.publisher == self.expected_account)
            })
            .collect();
        for id in own_deleted {
            self.moments.remove_post(id);
        }
        Ok(
            serde_json::json!({"kind":"moments_snapshot","moments":self.moments.view(&self.expected_account)}),
        )
    }

    pub(crate) async fn moments_user_page(
        &mut self,
        username: String,
        max_id: u64,
        md5: String,
        allowed: Arc<AtomicBool>,
        scope: Arc<AtomicBool>,
        scene_scope: Arc<AtomicBool>,
    ) -> Result<serde_json::Value, SessionError> {
        self.ensure_identity()?;
        if wechat_protocol::ordinary_identity(&username).is_err() || md5.len() > 4096 {
            return Err(SessionError::InvalidPage);
        }
        let lease = self.client.account_lease().map_err(classify)?;
        let guard_allowed = allowed.clone();
        let guard_scope = scope.clone();
        let guard_scene = scene_scope.clone();
        let current = move || {
            lease.current()
                && guard_allowed.load(Ordering::Acquire)
                && guard_scope.load(Ordering::Acquire)
                && guard_scene.load(Ordering::Acquire)
        };
        if !current() {
            return Err(SessionError::Terminal);
        }
        const MAX_EMPTY_GAP_PAGES: usize = 6;
        let mut requested_max_id = max_id;
        let cursor = wechat_ext_moments::UserPageCursor { md5, max_id };
        let page = loop {
            let guard = current.clone();
            let result = wechat_ext_moments::MomentsRpcClient::new(&self.rpc)
                .moments_user_page_guarded(username.clone(), cursor.clone(), move || {
                    anyhow::ensure!(guard(), "Moments scope ended");
                    Ok(())
                })
                .await;
            if !current() {
                return Err(SessionError::Terminal);
            }
            self.ensure_identity()?;
            let fetched = match result {
                Ok(page) => page,
                Err(error) => {
                    if let Some(code) = moments_rejection(&error) {
                        return Ok(
                            serde_json::json!({"kind":"moments_error","account":self.expected_account,
                            "momentsReadError":{"reason":"service_rejected","code":code}}),
                        );
                    }
                    return Err(classify(error));
                }
            };
            let should_advance_gap = fetched.posts.is_empty()
                && !fetched.reached_end
                && !fetched.unchanged
                && fetched.cursor.max_id != 0
                && fetched.cursor.max_id != requested_max_id
                && cursor.max_id == requested_max_id;
            if should_advance_gap {
                let mut current_page = fetched;
                let mut hops = 0usize;
                while current_page.posts.is_empty()
                    && !current_page.reached_end
                    && !current_page.unchanged
                    && current_page.cursor.max_id != 0
                    && current_page.cursor.max_id != requested_max_id
                    && hops < MAX_EMPTY_GAP_PAGES
                {
                    hops += 1;
                    requested_max_id = current_page.cursor.max_id;
                    let next_cursor = wechat_ext_moments::UserPageCursor {
                        md5: String::new(),
                        max_id: requested_max_id,
                    };
                    let guard = current.clone();
                    let next_result = wechat_ext_moments::MomentsRpcClient::new(&self.rpc)
                        .moments_user_page_guarded(username.clone(), next_cursor, move || {
                            anyhow::ensure!(guard(), "Moments scope ended");
                            Ok(())
                        })
                        .await;
                    if !current() {
                        return Err(SessionError::Terminal);
                    }
                    self.ensure_identity()?;
                    current_page = match next_result {
                        Ok(next_page) => next_page,
                        Err(error) => {
                            if let Some(code) = moments_rejection(&error) {
                                return Ok(
                                    serde_json::json!({"kind":"moments_error","account":self.expected_account,
                                    "momentsReadError":{"reason":"service_rejected","code":code}}),
                                );
                            }
                            return Err(classify(error));
                        }
                    };
                }
                break current_page;
            }
            break fetched;
        };
        let feed_changed = self.moments.apply_user_page_deletion_check(
            &username,
            max_id,
            &page,
            &self.expected_account,
        );
        let mut views = Vec::with_capacity(page.posts.len());
        for post in &page.posts {
            views.push(self.moments.view_post(post));
        }
        if max_id == 0 && !page.unchanged {
            let existing: std::collections::HashSet<String> =
                page.posts.iter().map(|p| p.id.clone()).collect();
            for deleted_view in self
                .moments
                .user_deleted_views(&username, &self.expected_account)
            {
                if let Some(id) = deleted_view.get("id").and_then(|v| v.as_str()) {
                    if !existing.contains(id) {
                        views.push(deleted_view);
                    }
                }
            }
        }
        let mut cover_post_view = None;
        if requested_max_id == 0 && page.cover_url.is_none() {
            if let Some(oid) = page
                .cover_object_id
                .as_deref()
                .and_then(|s| s.parse::<u64>().ok())
                .filter(|&id| id != 0)
            {
                let g = current.clone();
                if let Ok(Some(post)) = wechat_ext_moments::MomentsRpcClient::new(&self.rpc)
                    .moments_detail_or_deleted_guarded(oid, move || {
                        anyhow::ensure!(g(), "Moments scope ended");
                        Ok(())
                    })
                    .await
                {
                    cover_post_view = Some(self.moments.view_post(&post));
                }
            }
        }
        let can_load_more = !page.reached_end
            && !page.unchanged
            && page.cursor.max_id != 0
            && (requested_max_id == 0
                || page.cursor.max_id != requested_max_id
                || !page.posts.is_empty());
        let mut reply = serde_json::json!({
            "kind": "moments_user_page",
            "account": self.expected_account,
            "username": username,
            "momentsUserPage": {
                "username": username,
                "posts": views,
                "canLoadMore": can_load_more,
                "nextMaxId": page.cursor.max_id.to_string(),
                "md5": page.cursor.md5,
                "retTips": page.ret_tips,
                "unchanged": page.unchanged,
                "coverUrl": page.cover_url,
                "coverObjectId": page.cover_object_id,
                "coverPost": cover_post_view,
            }
        });
        if feed_changed {
            reply["moments"] = self.moments.view(&self.expected_account);
        }
        Ok(reply)
    }

    /// A user action only, never triggered by a received read marker. Claim
    /// this boundary before the network handoff, including ambiguous receipts.
    pub(crate) async fn read_moment_notices(
        &mut self,
        expected: &str,
        through: u32,
        allowed: Arc<AtomicBool>,
        scope: Arc<AtomicBool>,
    ) -> Result<serde_json::Value, SessionError> {
        self.ensure_identity()?;
        if expected != self.expected_account {
            return Err(SessionError::AccountMismatch);
        }
        let now = call_notifications::unix_seconds().ok_or(SessionError::InvalidPage)?;
        if through == 0
            || u64::from(through) > now.saturating_add(300)
            || through <= self.moments.last_notice_read
        {
            return Err(SessionError::InvalidPage);
        }
        let lease = self.client.account_lease().map_err(classify)?;
        let current =
            || lease.current() && allowed.load(Ordering::Acquire) && scope.load(Ordering::Acquire);
        if !current() {
            return Err(SessionError::Terminal);
        }
        let notification = wechat_protocol::MomentNoticesReadNotification {
            max_create_time: through,
            client_message_id: format!("MomentsUnreadMsgStatus:{through}"),
        };
        self.moments.last_notice_read = through;
        let result = tokio::time::timeout(
            std::time::Duration::from_secs(20),
            self.client
                .notify_moment_notices_read_guarded(&notification, || {
                    anyhow::ensure!(current(), "Moments read scope ended");
                    Ok(())
                }),
        )
        .await;
        if !current() {
            return Err(SessionError::Terminal);
        }
        let accepted = matches!(result, Ok(Ok(ref r)) if r.accepted);
        Ok(serde_json::json!({"kind":"moment_notices_read","account":expected,"accepted":accepted}))
    }

    pub(crate) async fn moments_sync(
        &mut self,
        key_b64: String,
        allowed: Arc<AtomicBool>,
        scope: Arc<AtomicBool>,
        scene_scope: Arc<AtomicBool>,
    ) -> Result<serde_json::Value, SessionError> {
        use base64::Engine as _;

        self.ensure_identity()?;
        let key = if key_b64.is_empty() {
            Vec::new()
        } else {
            base64::engine::general_purpose::STANDARD
                .decode(&key_b64)
                .map_err(|_| SessionError::InvalidPage)?
        };
        if key.len() > 65536 {
            return Err(SessionError::InvalidPage);
        }
        let lease = self.client.account_lease().map_err(classify)?;
        let guard_allowed = allowed.clone();
        let guard_scope = scope.clone();
        let guard_scene = scene_scope.clone();
        let current = move || {
            lease.current()
                && guard_allowed.load(Ordering::Acquire)
                && guard_scope.load(Ordering::Acquire)
                && guard_scene.load(Ordering::Acquire)
        };
        if !current() {
            return Err(SessionError::Terminal);
        }
        let attempts =
            wechat_ext_moments::MomentsSyncWireMode::attempts(&key, self.moments.sync_wire_mode);
        // An existing cursor must never silently become a fresh bootstrap.
        let mut last_err = None;
        let mut batch = None;
        for mode in attempts {
            let guard = current.clone();
            let res = wechat_ext_moments::MomentsRpcClient::new(&self.rpc)
                .moments_sync_with_mode_guarded(&key, mode, move || {
                    anyhow::ensure!(guard(), "Moments scope ended");
                    Ok(())
                })
                .await;
            if !current() {
                return Err(SessionError::Terminal);
            }
            self.ensure_identity()?;
            match res {
                Ok(b) => {
                    self.moments.sync_wire_mode = Some(mode);
                    batch = Some(b);
                    break;
                }
                Err(error) => {
                    let is_arg_err = moments_rejection(&error) == Some(-2);
                    last_err = Some(error);
                    if !is_arg_err {
                        break;
                    }
                }
            }
        }
        let batch = match batch {
            Some(batch) => batch,
            None => {
                let error = last_err.unwrap_or_else(|| anyhow::anyhow!("Moments sync failed"));
                if let Some(code) = moments_rejection(&error) {
                    return Ok(
                        serde_json::json!({"kind":"moments_error","account":self.expected_account,
                        "momentsReadError":{"reason":"service_rejected","code":code}}),
                    );
                }
                return Err(classify(error));
            }
        };
        self.apply_moments_sync(batch, current)
    }

    fn apply_moments_sync(
        &mut self,
        batch: wechat_ext_moments::MomentsSyncBatch,
        current: impl Fn() -> bool,
    ) -> Result<serde_json::Value, SessionError> {
        use base64::Engine as _;
        use sha2::{Digest as _, Sha256};
        let next_key = batch.merged_key().map_err(|_| SessionError::InvalidPage)?;
        if next_key.len() > MAX_CURSOR {
            return Err(SessionError::InvalidPage);
        }
        let next_key_b64 = base64::engine::general_purpose::STANDARD.encode(&next_key);
        let mut interactions = Vec::new();
        let mut observed = std::collections::HashSet::new();
        // Validate the whole batch before changing the cache or exposing a cursor.
        let mut deletions = Vec::new();
        for cmd in &batch.commands {
            if let Some(obj) = cmd
                .object(&self.expected_account)
                .map_err(|_| SessionError::InvalidPage)?
            {
                if obj.delete_flag != 0 {
                    let id = obj
                        .id
                        .parse::<u64>()
                        .map_err(|_| SessionError::InvalidPage)?;
                    if self
                        .moments
                        .get_post(id)
                        .is_some_and(|cached| cached.publisher != obj.publisher)
                    {
                        return Err(SessionError::InvalidPage);
                    }
                    deletions.push((id, obj));
                }
                continue;
            }
            if cmd.id == wechat_protocol::moments::SYNC_CMD_OBJECT {
                continue; // Explicit no-change object.
            }
            if let Some(group) = cmd.action_group().map_err(|_| SessionError::InvalidPage)? {
                use wechat_protocol::moments::SnsActionKind;
                let category = match SnsActionKind::from_wire(group.action.kind) {
                    Some(SnsActionKind::Like) => "like",
                    Some(SnsActionKind::Comment) => "comment",
                    Some(SnsActionKind::Mention) => "mention",
                    None if group.action.kind == 5 => "mention", // legacy iOS
                    // Ads and deletion controls are not ordinary inbox events.
                    // Only a validated object can authorize a change to the post.
                    Some(SnsActionKind::DeleteComment | SnsActionKind::DeletePost) => continue,
                    Some(kind) if kind.is_advertising() => continue,
                    _ => return Err(SessionError::InvalidPage),
                };
                let id = format!("{:x}", Sha256::digest(&group.raw));
                if !observed.insert(id.clone()) {
                    continue;
                }
                let ref_content = group.reference.map(|r| r.content).filter(|s| !s.is_empty());
                interactions.push(serde_json::json!({
                    "id": id,
                    "post_id": group.object_id,
                    "from_username": group.action.from_username,
                    "from_nickname": group.action.from_nickname,
                    "to_username": group.action.to_username,
                    "to_nickname": group.action.to_nickname,
                    "kind": group.action.kind,
                    "category": category,
                    "content": group.action.content,
                    "created_at": group.action.created_at.unwrap_or(0),
                    "comment_id": group.action.comment_id,
                    "reply_comment_id": group.action.reply_comment_id,
                    "comment_id2": group.action.comment_id2.map(|v| v.to_string()),
                    "reply_comment_id2": group.action.reply_comment_id2.map(|v| v.to_string()),
                    "ref_content": ref_content,
                }));
            } else {
                // Unknown commands have no durable receipt on iOS. Do not acknowledge them.
                return Err(SessionError::InvalidPage);
            }
        }
        if !current() {
            return Err(SessionError::Terminal);
        }
        let moments_changed = !deletions.is_empty();
        for (id, obj) in deletions {
            if obj.publisher == self.expected_account {
                self.moments.remove_post(id);
            } else {
                if !self.moments.posts.contains_key(&id) {
                    self.moments.put_user_post(obj);
                }
                self.moments.mark_remote_deleted(id);
            }
        }
        let has_more = batch.continuation_flags.is_some_and(|f| f != 0);
        let mut sync_payload = serde_json::json!({
            "next_key": next_key_b64,
            "has_more": has_more,
            "interactions": interactions,
        });
        if moments_changed {
            sync_payload["moments"] = self.moments.view(&self.expected_account);
        }
        Ok(serde_json::json!({
            "kind": "moments_sync",
            "account": self.expected_account,
            "momentsSync": sync_payload,
        }))
    }

    pub(crate) async fn moments_detail(
        &mut self,
        post_id: String,
        allowed: Arc<AtomicBool>,
        scope: Arc<AtomicBool>,
        scene_scope: Arc<AtomicBool>,
    ) -> Result<serde_json::Value, SessionError> {
        self.ensure_identity()?;
        let id = post_id
            .parse::<u64>()
            .ok()
            .filter(|&v| v != 0 && v.to_string() == post_id)
            .ok_or(SessionError::InvalidPage)?;
        let lease = self.client.account_lease().map_err(classify)?;
        let guard_allowed = allowed.clone();
        let guard_scope = scope.clone();
        let guard_scene = scene_scope.clone();
        let current = move || {
            lease.current()
                && guard_allowed.load(Ordering::Acquire)
                && guard_scope.load(Ordering::Acquire)
                && guard_scene.load(Ordering::Acquire)
        };
        if !current() {
            return Err(SessionError::Terminal);
        }
        let guard = current.clone();
        let post = wechat_ext_moments::MomentsRpcClient::new(&self.rpc)
            .moments_detail_or_deleted_guarded(id, move || {
                anyhow::ensure!(guard(), "Moments scope ended");
                Ok(())
            })
            .await;
        if !current() {
            return Err(SessionError::Terminal);
        }
        self.ensure_identity()?;
        let post = match post {
            Ok(Some(post)) => post,
            Ok(None) => {
                let is_own = self
                    .moments
                    .get_post(id)
                    .is_some_and(|p| p.publisher == self.expected_account);
                if is_own {
                    self.moments.remove_post(id);
                } else {
                    self.moments.mark_remote_deleted(id);
                }
                if !is_own {
                    if let Some(cached) = self.moments.get_post(id).cloned() {
                        let view = self.moments.view_post(&cached);
                        return Ok(serde_json::json!({
                            "kind": "moments_detail",
                            "account": self.expected_account,
                            "momentPost": view,
                            "momentDeleted": true,
                            "moments": self.moments.view(&self.expected_account),
                        }));
                    }
                }
                return Ok(serde_json::json!({
                    "kind": "moments_error",
                    "account": self.expected_account,
                    "momentDeleted": true,
                    "momentsReadError": {"reason": "post_deleted", "code": serde_json::Value::Null},
                    "moments": self.moments.view(&self.expected_account),
                }));
            }
            Err(error) => {
                if let Some(code) = moments_rejection(&error) {
                    return Ok(serde_json::json!({
                        "kind": "moments_error",
                        "account": self.expected_account,
                        "momentsReadError": {"reason": "service_rejected", "code": code},
                        "moments": self.moments.view(&self.expected_account),
                    }));
                }
                return Err(classify(error));
            }
        };
        if post.delete_flag != 0 {
            if post.publisher == self.expected_account {
                self.moments.remove_post(id);
            } else {
                self.moments.put_user_post(post.clone());
                self.moments.mark_remote_deleted(id);
            }
        } else {
            self.moments.put_user_post(post.clone());
        }
        let view = self.moments.view_post(&post);
        Ok(serde_json::json!({
            "kind": "moments_detail",
            "account": self.expected_account,
            "momentPost": view,
            "moments": self.moments.view(&self.expected_account),
        }))
    }

    pub(crate) async fn moments_submit(
        &mut self,
        intent: crate::moments::Intent,
        allowed: Arc<AtomicBool>,
        scope: Arc<AtomicBool>,
        scene_scope: Arc<AtomicBool>,
    ) -> serde_json::Value {
        use std::time::{SystemTime, UNIX_EPOCH};
        use wechat_ext_moments::MomentPost;
        let result = |status: &str, reason: &str| serde_json::json!({"kind":"moments_outcome","account":self.expected_account,"momentsOutcome":{"operation":intent.operation,"post":intent.post,"status":status,"reason":reason}});
        if self.ensure_identity().is_err() || !self.moments.accepts(&intent, &self.expected_account)
        {
            return result("not_submitted", "stale_or_invalid_intent");
        }
        let Ok(lease) = self.client.account_lease() else {
            return result("not_submitted", "account_ended");
        };
        let guard_allowed = allowed.clone();
        let guard_scope = scope.clone();
        let guard_scene = scene_scope.clone();
        let current = move || {
            lease.current()
                && guard_allowed.load(Ordering::Acquire)
                && guard_scope.load(Ordering::Acquire)
                && guard_scene.load(Ordering::Acquire)
        };
        if !current() {
            return result("not_submitted", "scope_ended");
        }
        let Ok(id) = intent.post.parse::<u64>() else {
            return result("not_submitted", "invalid_target");
        };
        let guard = current.clone();
        let fresh = match wechat_ext_moments::MomentsRpcClient::new(&self.rpc)
            .moments_detail_or_deleted_guarded(id, move || {
                anyhow::ensure!(guard(), "Moments scope ended");
                Ok(())
            })
            .await
        {
            Ok(Some(v)) if current() => {
                if v.delete_flag != 0 {
                    let is_own = self
                        .moments
                        .get_post(id)
                        .is_some_and(|p| p.publisher == self.expected_account);
                    if is_own {
                        self.moments.remove_post(id);
                    } else {
                        self.moments.mark_remote_deleted(id);
                    }
                    let mut outcome = result(
                        "not_submitted",
                        if is_own {
                            "own_post_deleted"
                        } else {
                            "post_deleted"
                        },
                    );
                    outcome["moments"] = self.moments.view(&self.expected_account);
                    return outcome;
                }
                v
            }
            Ok(None) if current() => {
                let is_own = self
                    .moments
                    .get_post(id)
                    .is_some_and(|p| p.publisher == self.expected_account);
                if is_own {
                    self.moments.remove_post(id);
                } else {
                    self.moments.mark_remote_deleted(id);
                }
                let mut outcome = result(
                    "not_submitted",
                    if is_own {
                        "own_post_deleted"
                    } else {
                        "post_deleted"
                    },
                );
                outcome["moments"] = self.moments.view(&self.expected_account);
                return outcome;
            }
            Ok(_) => return result("not_submitted", "readback_unavailable"),
            Err(err) => {
                if current() && moments_rejection(&err).is_some() {
                    return result("not_submitted", "service_rejected");
                }
                return result("not_submitted", "readback_unavailable");
            }
        };
        if self
            .moments
            .get_post(id)
            .is_none_or(|p| p.publisher != fresh.publisher)
        {
            return result("not_submitted", "target_changed");
        }
        let reply_target =
            match crate::moments::write_preflight(&intent, &fresh, &self.expected_account) {
                Ok(target) => target,
                Err(reason) => return result("not_submitted", reason),
            };
        let mut display = String::new();
        if matches!(intent.kind.as_str(), "like" | "comment") {
            let card = match self
                .own_account_nickname(allowed.clone(), scope.clone())
                .await
            {
                Ok(v) if current() => v,
                _ => return result("not_submitted", "sender_display_unavailable"),
            };
            display = card
                .get("ownNickname")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .to_owned();
            if display.is_empty() {
                return result("not_submitted", "sender_display_unavailable");
            }
        }
        let Some(created_at) = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .ok()
            .and_then(|d| u32::try_from(d.as_secs()).ok())
        else {
            return result("not_submitted", "clock_unavailable");
        };
        let Some(sequence) = crate::moments::reserve_sequence() else {
            return result("not_submitted", "sequence_unavailable");
        };
        self.moments.attempts.insert(intent.operation.clone());
        let submitted = Arc::new(AtomicBool::new(false));
        let marker = submitted.clone();
        let guard = current.clone();
        let before = move || {
            anyhow::ensure!(guard(), "Moments scope ended");
            marker.store(true, Ordering::Release);
            Ok(())
        };
        let reply: Result<Option<MomentPost>, anyhow::Error> = match intent.kind.as_str() {
            "like" => {
                wechat_ext_moments::MomentsRpcClient::new(&self.rpc)
                    .moments_action_guarded(
                        id,
                        fresh.publisher.clone(),
                        display,
                        intent.content.clone(),
                        1,
                        created_at,
                        sequence,
                        before,
                    )
                    .await
            }
            "comment" => {
                if let Some(target) = reply_target {
                    wechat_ext_moments::MomentsRpcClient::new(&self.rpc)
                        .moments_reply_comment_guarded(
                            id,
                            fresh.publisher.clone(),
                            display,
                            intent.content.clone(),
                            target,
                            created_at,
                            sequence,
                            before,
                        )
                        .await
                } else {
                    wechat_ext_moments::MomentsRpcClient::new(&self.rpc)
                        .moments_action_guarded(
                            id,
                            fresh.publisher.clone(),
                            display,
                            intent.content.clone(),
                            2,
                            created_at,
                            sequence,
                            before,
                        )
                        .await
                }
            }
            "unlike" => wechat_ext_moments::MomentsRpcClient::new(&self.rpc)
                .moments_operation_guarded(id, None, before)
                .await
                .map(|_| None),
            "delete_comment" => wechat_ext_moments::MomentsRpcClient::new(&self.rpc)
                .moments_operation_guarded(id, intent.comment, before)
                .await
                .map(|_| None),
            "delete_post" => wechat_ext_moments::MomentsRpcClient::new(&self.rpc)
                .moments_delete_own_post_guarded(fresh.clone(), before)
                .await
                .map(|_| None),
            _ => unreachable!(),
        };
        let post = match reply {
            Ok(Some(post)) => Some(post),
            // A deleted post need not remain readable. Do not classify a failed
            // detail read as deletion or automatically repeat the mutation.
            Ok(None) if intent.kind == "delete_post" => None,
            Ok(None) if current() => {
                let guard = current.clone();
                wechat_ext_moments::MomentsRpcClient::new(&self.rpc)
                    .moments_detail_guarded(id, move || {
                        anyhow::ensure!(guard(), "Moments scope ended");
                        Ok(())
                    })
                    .await
                    .ok()
            }
            Ok(None) => None,
            Err(error) => {
                if is_session_rejected(&error) {
                    let mut outcome = result("needs_review", "authorization_ended");
                    outcome["error"] = serde_json::json!("approval_required");
                    return outcome;
                }
                let status = if !submitted.load(Ordering::Acquire)
                    || error.is::<wechat_protocol::NativeRequestNotSubmitted>()
                {
                    "not_submitted"
                } else if moments_rejection(&error).is_some() {
                    "rejected"
                } else {
                    "needs_review"
                };
                return result(status, "submission_result_unavailable");
            }
        };
        if intent.kind == "delete_post" {
            let removed = if current() {
                self.moments.remove_post(id);
                true
            } else {
                false
            };
            let mut outcome = result(
                if removed {
                    "accepted"
                } else {
                    "accepted_sync_pending"
                },
                "deleted",
            );
            if current() {
                outcome["moments"] = self.moments.view(&self.expected_account);
            }
            return outcome;
        }
        let mut reconciled = post.as_ref().is_some_and(|post| {
            crate::moments::reconciled(&intent, &fresh, post, &self.expected_account)
        });
        if current() {
            if let Some(post) = post {
                let view = self.moments.view_post(&post);
                reconciled &= self.moments.update_post(post);
                if reconciled {
                    let mut outcome = result("accepted", "");
                    outcome["moments"] = self.moments.view(&self.expected_account);
                    outcome["momentPost"] = view;
                    return outcome;
                }
            }
        }
        let mut outcome = result(
            if reconciled && current() {
                "accepted"
            } else {
                "accepted_sync_pending"
            },
            "",
        );
        if current() {
            outcome["moments"] = self.moments.view(&self.expected_account);
        }
        outcome
    }

    pub(crate) async fn moments_publish(
        &mut self,
        intent: crate::moments::PublishIntent,
        media_blobs: &[&[u8]],
        allowed: Arc<AtomicBool>,
        scope: Arc<AtomicBool>,
        scene_scope: Arc<AtomicBool>,
        transfer_allowed: Option<Arc<AtomicBool>>,
    ) -> serde_json::Value {
        use base64::Engine as _;
        use md5::{Digest as _, Md5};
        use std::io::Cursor;
        use std::time::{Duration, SystemTime, UNIX_EPOCH};
        use wechat_ext_moments::SnsNormalCdnRoute;
        use wechat_ext_moments::{
            build_moment_platform_report, sns_upload_header_selector, upload_sns_media_async,
            MomentPlatformReportInput, MomentPlatformReportKey, MomentPostIntent,
            MomentPostLocation, MomentPostPayload, MomentPostVisibility, MomentUploadedImage,
            MomentUploadedVideo, MomentVideoMultiSpec, SnsCdnFileMode, SnsCdnRsaPublicKey,
            SnsUploadError, SnsUploadRequest,
        };

        let result = |status: &str, reason: &str, code: Option<i32>, post_id: Option<&str>| {
            let mut outcome = serde_json::json!({
                "operation": intent.operation,
                "status": status,
                "reason": reason,
            });
            if let Some(code) = code {
                outcome["code"] = serde_json::json!(code);
            }
            if let Some(post_id) = post_id {
                outcome["postId"] = serde_json::json!(post_id);
            }
            serde_json::json!({
                "kind": "moments_publish_outcome",
                "account": self.expected_account,
                "momentsPublishOutcome": outcome,
            })
        };

        if self.ensure_identity().is_err() {
            return result("not_submitted", "account_mismatch", None, None);
        }
        if let Err(reason) =
            self.moments
                .accepts_publish(&intent, media_blobs.len(), &self.expected_account)
        {
            return result("not_submitted", reason, None, None);
        }
        let Ok(lease) = self.client.account_lease() else {
            return result("not_submitted", "account_ended", None, None);
        };
        let guard_allowed = allowed.clone();
        let guard_scope = scope.clone();
        let guard_scene = scene_scope.clone();
        let guard_transfer = transfer_allowed.clone();
        let current = move || {
            lease.current()
                && guard_allowed.load(Ordering::Acquire)
                && guard_scope.load(Ordering::Acquire)
                && guard_scene.load(Ordering::Acquire)
                && guard_transfer
                    .as_ref()
                    .is_none_or(|flag| flag.load(Ordering::Acquire))
        };
        if !current() {
            return result("not_submitted", "scope_ended", None, None);
        }

        let Some(now_duration) = SystemTime::now().duration_since(UNIX_EPOCH).ok() else {
            return result("not_submitted", "clock_unavailable", None, None);
        };
        let now_secs = now_duration.as_secs();
        let created_at = intent.created_at;
        if now_secs.abs_diff(u64::from(created_at)) > 60 {
            return result("not_submitted", "clock_unavailable", None, None);
        }
        let upload_token = intent.operation.replace('-', "");
        let now_micros = now_duration.subsec_micros().clamp(1, 999_999);

        // Fresh platform report: use explicit override when given, otherwise build from
        // session identity + live host platform context.
        let wc_report = if let Some(report_b64) =
            intent.wc_report_base64.as_deref().filter(|s| !s.is_empty())
        {
            let Ok(bytes) = base64::engine::general_purpose::STANDARD.decode(report_b64) else {
                return result("not_submitted", "invalid_platform_report", None, None);
            };
            if bytes.is_empty() || bytes.len() > 64 * 1024 {
                return result("not_submitted", "invalid_platform_report", None, None);
            }
            bytes
        } else {
            let Ok(state) = self.client.export_account_state() else {
                return result("not_submitted", "account_ended", None, None);
            };
            let device_id_hex = if state.device.device_id.is_empty() {
                format!("{:x}", Md5::digest(self.expected_account.as_bytes()))
            } else {
                state
                    .device
                    .device_id
                    .iter()
                    .take(16)
                    .map(|b| format!("{b:02x}"))
                    .collect()
            };
            let ctx = intent.platform_context.clone().unwrap_or_default();
            let pick = |opt: Option<String>, fallback: &str| {
                opt.filter(|v| !v.is_empty())
                    .unwrap_or_else(|| fallback.to_string())
            };
            let input = MomentPlatformReportInput {
                collection_seconds: now_secs,
                collection_micros: now_micros,
                device_id_hex,
                os_version: pick(ctx.os_version, &state.device.device_type),
                os_build: pick(ctx.os_build, "Darwin"),
                hw_model: pick(ctx.hw_model, &state.device.device_type),
                hw_machine: pick(ctx.hw_machine, "arm64"),
                hw_ncpu: ctx.hw_ncpu.unwrap_or(6).max(1),
                host_name: pick(ctx.host_name, "iPhone"),
                language: pick(ctx.language, "zh"),
                country: pick(ctx.country, "CN"),
                bundle_id: pick(ctx.bundle_id, "dev.agentwechat.xiaomei"),
                bundle_name: pick(ctx.bundle_name, "LiteTalk"),
                bundle_version: pick(ctx.bundle_version, "0.1.0"),
                app_support_path: pick(ctx.app_support_path, ""),
                ethernet_mac: ctx.ethernet_mac.unwrap_or_default(),
                first_install_time: ctx
                    .first_install_time
                    .filter(|&v| v > 0)
                    .unwrap_or(now_secs),
                boot_time_sec: ctx
                    .boot_time_sec
                    .filter(|&v| v > 0)
                    .unwrap_or_else(|| now_secs.saturating_sub(3600)),
                kernel_sysname: pick(ctx.kernel_sysname, "Darwin"),
                kernel_nodename: pick(ctx.kernel_nodename, "iPhone.local"),
                kernel_release: pick(ctx.kernel_release, "24.0.0"),
                kernel_version: pick(ctx.kernel_version, "Darwin Kernel"),
                kernel_machine: pick(ctx.kernel_machine, "arm64"),
            };
            let Ok(built) =
                build_moment_platform_report(&input, &MomentPlatformReportKey::default_v3())
            else {
                return result("not_submitted", "platform_report_unavailable", None, None);
            };
            built
        };

        let visibility = match intent.visibility.as_str() {
            "only_me" => MomentPostVisibility::OnlyMe,
            "friends" => MomentPostVisibility::Friends,
            "visible_to" => MomentPostVisibility::VisibleTo {
                users: intent.visible_users.clone(),
                tag_ids: intent.visible_tag_ids.clone(),
            },
            "hidden_from" => MomentPostVisibility::HiddenFrom {
                users: intent.hidden_users.clone(),
                tag_ids: intent.hidden_tag_ids.clone(),
            },
            _ => return result("not_submitted", "invalid_visibility", None, None),
        };

        // Pre-validate media & config prerequisites BEFORE reserving attempt or touching network.
        use wechat_protocol::moments as up;
        let standard = standard_moments_upload(&intent, self.direct_cdn.is_some());
        let rsa_key = if !standard
            && matches!(
                intent.media_kind.as_str(),
                "images" | "photo_article" | "video"
            ) {
            if let Some(raw_key) = intent.cdn_rsa_key.as_ref() {
                let Some(modulus_be) = crate::moments::decode_hex_bytes(&raw_key.modulus_hex, 512)
                else {
                    return result("not_submitted", "invalid_upload_config", None, None);
                };
                let Some(exponent_be) = crate::moments::decode_hex_bytes(&raw_key.exponent_hex, 8)
                else {
                    return result("not_submitted", "invalid_upload_config", None, None);
                };
                let key = SnsCdnRsaPublicKey {
                    version: raw_key.version.clone(),
                    modulus_be,
                    exponent_be,
                };
                if key.validate().is_err() {
                    return result("not_submitted", "invalid_upload_config", None, None);
                }
                Some(key)
            } else {
                let Ok(default_key) = SnsCdnRsaPublicKey::default_sns_v1() else {
                    return result("not_submitted", "upload_config_unavailable", None, None);
                };
                Some(default_key)
            }
        } else {
            None
        };

        let video_multi_spec = if intent.media_kind == "video" {
            if let Some(spec) = intent.video_multi_spec.as_ref() {
                if spec.quality_level == 0
                    || spec.raw_multi_spec.is_empty()
                    || spec.raw_multi_spec.len() > 16 * 1024
                {
                    return result("not_submitted", "invalid_video_config", None, None);
                }
                Some(MomentVideoMultiSpec {
                    quality_level: spec.quality_level,
                    raw_multi_spec: spec.raw_multi_spec.clone(),
                })
            } else {
                None
            }
        } else {
            None
        };

        let mut image_dims: Vec<(u32, u32)> = Vec::new();
        let mut video_dims: Option<(u32, u32)> = None;
        if matches!(intent.media_kind.as_str(), "images" | "photo_article") {
            for blob in media_blobs {
                if blob.len() < 4
                    || blob.len() > 4 * 1024 * 1024
                    || !blob.starts_with(&[0xff, 0xd8, 0xff])
                    || !blob.ends_with(&[0xff, 0xd9])
                {
                    return result("not_submitted", "invalid_media_payload", None, None);
                }
                let Ok(dims) = image::ImageReader::new(Cursor::new(blob))
                    .with_guessed_format()
                    .ok()
                    .and_then(|r| r.into_dimensions().ok())
                    .ok_or(())
                else {
                    return result("not_submitted", "invalid_media_payload", None, None);
                };
                if !(1..=32768).contains(&dims.0) || !(1..=32768).contains(&dims.1) {
                    return result("not_submitted", "invalid_media_payload", None, None);
                }
                image_dims.push(dims);
            }
        } else if intent.media_kind == "video" {
            let movie = media_blobs[0];
            let poster = media_blobs[1];
            if movie.is_empty()
                || movie.len() > 16 * 1024 * 1024
                || poster.len() < 4
                || poster.len() > wechat_protocol::moments::MAX_SNS_COVER_BYTES
                || !poster.starts_with(&[0xff, 0xd8, 0xff])
                || !poster.ends_with(&[0xff, 0xd9])
            {
                return result("not_submitted", "invalid_media_payload", None, None);
            }
            let Ok(dims) = image::ImageReader::new(Cursor::new(poster))
                .with_guessed_format()
                .ok()
                .and_then(|r| r.into_dimensions().ok())
                .ok_or(())
            else {
                return result("not_submitted", "invalid_media_payload", None, None);
            };
            if !(1..=32768).contains(&dims.0) || !(1..=32768).contains(&dims.1) {
                return result("not_submitted", "invalid_media_payload", None, None);
            }
            video_dims = Some(dims);
        }

        // Reserve one-shot operation before starting any network traffic.
        self.moments.last_publish_time = created_at;
        self.moments.attempts.insert(intent.operation.clone());

        let file_mode = if intent.file_encrypted {
            SnsCdnFileMode::Aes128Ecb
        } else {
            SnsCdnFileMode::Plaintext
        };

        let payload = match intent.media_kind.as_str() {
            "none" => MomentPostPayload::PlainText {
                content: intent.content.clone(),
            },
            "images" | "photo_article" | "video" => {
                let video = intent.media_kind == "video";
                let scene = intent.upload_scene.unwrap_or(if video {
                    up::SNS_VIDEO_APP_TYPE
                } else if standard {
                    up::SNS_PHOTO_APP_TYPE
                } else {
                    116
                });
                let file_type = intent.upload_file_type.unwrap_or(if video {
                    up::SNS_VIDEO_FILE_TYPE
                } else {
                    up::SNS_PHOTO_FILE_TYPE
                });
                let selector = if video {
                    SnsNormalCdnRoute::ordinary_video_upload(scene, file_type)
                } else {
                    SnsNormalCdnRoute::ordinary_image_upload(scene, file_type)
                };
                let guard = current.clone();
                // One authenticated response supplies both the stricter iOS IP
                // allowlist and the upstream typed routes. No fallback after I/O.
                let (cdn_config, routes) = match self
                    .rpc
                    .cdn_bootstrap_guarded(
                        move |state, reply| {
                            let cfg = wechat_ext_moments::decode_sns_normal_cdn_config(
                                reply, state, selector,
                            )?;
                            let routes = standard
                                .then(|| up::decode_sns_cdn_routes(reply, state))
                                .transpose()?;
                            Ok((cfg, routes))
                        },
                        move || {
                            anyhow::ensure!(guard(), "Moments scope ended");
                            Ok(())
                        },
                    )
                    .await
                {
                    Ok(cfg) if current() => cfg,
                    Ok(_) => return result("not_submitted", "scope_ended", None, None),
                    Err(error) => {
                        if is_session_rejected(&error) {
                            let mut outcome =
                                result("not_submitted", "authorization_ended", None, None);
                            outcome["error"] = serde_json::json!("approval_required");
                            return outcome;
                        }
                        return result("not_submitted", "cdn_config_unavailable", None, None);
                    }
                };
                let direct_scope = if let Some(direct) = self.direct_cdn.clone() {
                    let lease_for_cdn = match self.client.account_lease() {
                        Ok(l) => l,
                        Err(_) => return result("not_submitted", "account_ended", None, None),
                    };
                    let check_cur = current.clone();
                    Some(Arc::new(move || {
                        lease_for_cdn.current() && direct.load(Ordering::Acquire) && check_cur()
                    }) as CdnFence)
                } else {
                    None
                };
                let Ok(streams) = crate::native_transport::bind_sns_cdn_streams(
                    &cdn_config,
                    &self.transport,
                    direct_scope,
                ) else {
                    return result("not_submitted", "cdn_config_unavailable", None, None);
                };

                let mut uploaded = Vec::with_capacity(image_dims.len());
                let mut uploaded_video = None;
                let dims = image_dims.into_iter().chain(video_dims);
                for (index, (width, height)) in dims.enumerate() {
                    if !current() {
                        return result("not_submitted", "scope_ended", None, None);
                    }
                    let blob = media_blobs[index];
                    let timeout = Duration::from_secs(if video { 60 } else { 30 });
                    let cover = video.then(|| media_blobs[1].to_vec());
                    let md5_hex = format!("{:x}", Md5::digest(blob));
                    let uploaded_urls = if let Some(routes) = &routes {
                        let asset = up::SnsUpload {
                            kind: if video {
                                up::SnsUploadKind::Video
                            } else {
                                up::SnsUploadKind::Photo
                            },
                            data: blob.to_vec(),
                            file_key: if video {
                                format!("sns_vid_{}", upload_token)
                            } else {
                                up::sns_photo_file_key(now_duration.as_millis() as u64, index)
                            },
                            width,
                            height,
                            cover,
                        };
                        up::upload_sns(routes, &asset, streams.as_ref(), timeout)
                            .await
                            .and_then(|r| {
                                wechat_ext_moments::standard_upload_urls(r, blob.len(), &md5_hex)
                            })
                    } else {
                        let Some(rsa_key) = &rsa_key else {
                            return result(
                                "not_submitted",
                                "upload_config_unavailable",
                                None,
                                None,
                            );
                        };
                        let upload_req = SnsUploadRequest {
                            task_id: if video {
                                format!("sns_vid_{}", upload_token)
                            } else {
                                format!("sns_img_{}_{}", upload_token, index)
                            },
                            file_type,
                            app_type: scene,
                            header_selector: intent
                                .header_selector
                                .unwrap_or_else(|| sns_upload_header_selector(scene, file_type)),
                            file_mode,
                            rsa_key: rsa_key.clone(),
                            data: blob.to_vec(),
                            thumb_data: cover,
                            thumb_file_type: None,
                            image_dimensions: (!video).then_some((width, height)),
                            wx_msg_signature: None,
                            timeout,
                        };
                        upload_sns_media_async(
                            &cdn_config,
                            &upload_req,
                            streams.as_ref(),
                            self.transport.clock.as_ref(),
                            |_, _| {
                                anyhow::ensure!(current(), "Moments upload cancelled");
                                Ok(())
                            },
                        )
                        .await
                        .map(|r| (r.file_url, r.thumb_url))
                    };
                    if !current() {
                        return result("needs_review", "media_upload_uncertain", None, None);
                    }
                    let (file_url, thumb_url) = match uploaded_urls {
                        Ok(pair) => pair,
                        Err(error) => {
                            let diag = error
                                .downcast_ref::<SnsUploadError>()
                                .map(|e| e.diagnostic_code());
                            let (status, reason) = upload_outcome(&error);
                            return result(status, reason, diag, None);
                        }
                    };
                    if video {
                        let Some(thumb_url) = thumb_url else {
                            return result(
                                "needs_review",
                                "media_upload_uncertain",
                                Some(SnsUploadError::Incomplete.diagnostic_code()),
                                None,
                            );
                        };
                        uploaded_video = Some(MomentUploadedVideo {
                            url: file_url,
                            thumb_url,
                            md5: md5_hex,
                            width,
                            height,
                            total_size: blob.len() as u64,
                            duration_seconds: intent.video_duration_seconds,
                        });
                    } else {
                        uploaded.push(MomentUploadedImage {
                            thumb_url: thumb_url.unwrap_or_else(|| file_url.clone()),
                            url: file_url,
                            width,
                            height,
                            total_size: blob.len() as u64,
                        });
                    }
                }
                if video {
                    let Some(video) = uploaded_video else {
                        return result("not_submitted", "media_upload_failed", None, None);
                    };
                    let multi_spec = video_multi_spec;
                    if intent.content.trim().is_empty() {
                        MomentPostPayload::SingleVideo { video, multi_spec }
                    } else {
                        MomentPostPayload::SingleVideoText {
                            content: intent.content.clone(),
                            video,
                            multi_spec,
                        }
                    }
                } else if intent.media_kind == "photo_article" {
                    let Some(mut card) = intent.share_card.clone() else {
                        return result("not_submitted", "invalid_share_card", None, None);
                    };
                    let wechat_ext_moments::MomentPostShareCard::PhotoArticle {
                        uploaded: cover,
                        ..
                    } = &mut card
                    else {
                        return result("not_submitted", "invalid_share_card", None, None);
                    };
                    let [image] = uploaded.as_slice() else {
                        return result("not_submitted", "media_upload_failed", None, None);
                    };
                    let Ok(media) = image.as_post_media() else {
                        return result("not_submitted", "media_upload_failed", None, None);
                    };
                    *cover = Some(Box::new(media));
                    MomentPostPayload::ShareCard {
                        content: intent.content.clone(),
                        card,
                    }
                } else {
                    let has_text = !intent.content.trim().is_empty();
                    match (uploaded.len(), has_text) {
                        (1, false) => MomentPostPayload::SingleImage {
                            image: uploaded.into_iter().next().unwrap(),
                        },
                        (1, true) => MomentPostPayload::SingleImageText {
                            content: intent.content.clone(),
                            image: uploaded.into_iter().next().unwrap(),
                        },
                        (_, false) => MomentPostPayload::Images { images: uploaded },
                        (_, true) => MomentPostPayload::ImagesText {
                            content: intent.content.clone(),
                            images: uploaded,
                        },
                    }
                }
            }
            "share_card" => {
                let Some(mut card) = intent.share_card.clone() else {
                    return result("not_submitted", "invalid_share_card", None, None);
                };
                if let wechat_ext_moments::MomentPostShareCard::FavoriteNote {
                    id,
                    sequence,
                    revision,
                    material,
                } = &mut card
                {
                    let pinned = super::favorite_notes::Version {
                        id: *id,
                        sequence: *sequence,
                        revision: revision.clone(),
                    };
                    let Ok(detail) = self.fresh_favorite(*id, current.clone()).await else {
                        return result("not_submitted", "favorite_unavailable", None, None);
                    };
                    if !current() || !pinned.matches(&detail) {
                        return result("not_submitted", "favorite_changed", None, None);
                    }
                    let Some(note) =
                        super::favorite_assets::post_note(&detail, &self.expected_account)
                    else {
                        return result("not_submitted", "invalid_share_card", None, None);
                    };
                    *material = Some(Box::new(note));
                }
                MomentPostPayload::ShareCard {
                    content: intent.content.clone(),
                    card,
                }
            }
            _ => return result("not_submitted", "invalid_media_payload", None, None),
        };

        let location = intent.location.as_ref().map(|loc| MomentPostLocation {
            city: loc.city.clone(),
            latitude: loc.latitude,
            longitude: loc.longitude,
            poi_name: loc.poi_name.clone(),
            poi_address: loc.poi_address.clone(),
            poi_scale: loc.poi_scale,
            poi_info_url: loc.poi_info_url.clone(),
            poi_classify_id: loc.poi_classify_id.clone(),
            poi_classify_type: loc.poi_classify_type,
            poi_clickable_status: loc.poi_clickable_status,
            country: loc.country.clone(),
            poi_address_name: loc.poi_address_name.clone(),
        });

        let post_intent = MomentPostIntent {
            created_at,
            visibility,
            with_users: intent.remind_users.clone(),
            location,
            wc_report,
            payload,
        };

        let submitted = Arc::new(AtomicBool::new(false));
        let marker = submitted.clone();
        let guard = current.clone();
        let before = move || {
            anyhow::ensure!(guard(), "Moments scope ended");
            anyhow::ensure!(!marker.swap(true, Ordering::AcqRel), "duplicate post");
            Ok(())
        };

        match wechat_ext_moments::MomentsRpcClient::new(&self.rpc)
            .moments_post_guarded(post_intent, before)
            .await
        {
            Ok(post) => {
                let post_id = post.id.clone();
                let post_view = self.moments.view_post(&post);
                let updated = current() && self.moments.update_post(post);
                let mut outcome = result(
                    if updated {
                        "accepted"
                    } else {
                        "accepted_sync_pending"
                    },
                    "",
                    None,
                    Some(&post_id),
                );
                if current() {
                    outcome["moments"] = self.moments.view(&self.expected_account);
                    outcome["momentPost"] = post_view;
                }
                outcome
            }
            Err(error) => {
                if is_session_rejected(&error) {
                    let mut outcome = result(
                        if submitted.load(Ordering::Acquire) {
                            "needs_review"
                        } else {
                            "not_submitted"
                        },
                        "authorization_ended",
                        None,
                        None,
                    );
                    outcome["error"] = serde_json::json!("approval_required");
                    return outcome;
                }
                if !submitted.load(Ordering::Acquire)
                    || error.is::<wechat_protocol::NativeRequestNotSubmitted>()
                {
                    return result(
                        "not_submitted",
                        "submission_precondition_failed",
                        None,
                        None,
                    );
                }
                if let Some(code) = moments_rejection(&error) {
                    return result("rejected", "service_rejected", Some(code), None);
                }
                result("needs_review", "submission_result_unavailable", None, None)
            }
        }
    }

    pub(crate) async fn moments_update_cover<F>(
        &self,
        data: &[u8],
        current: F,
    ) -> anyhow::Result<(String, Option<String>)>
    where
        F: Fn() -> bool + Clone + Send + Sync + 'static,
    {
        use md5::{Digest as _, Md5};
        use std::time::{Duration, SystemTime, UNIX_EPOCH};
        use wechat_ext_moments::{
            sns_upload_header_selector, upload_sns_media_async, SnsCdnFileMode, SnsCdnRsaPublicKey,
            SnsNormalCdnRoute, SnsUploadRequest,
        };
        use wechat_protocol::moments as up;
        anyhow::ensure!(
            !data.is_empty() && data.len() <= wechat_media::MAX_PROFILE_IMAGE_INPUT_BYTES,
            "invalid_cover_size"
        );
        anyhow::ensure!(current(), "Moments scope ended");
        let prepared = wechat_media::prepare_moments_cover_image(data)
            .map_err(|_| anyhow::anyhow!("invalid_cover_image"))?;

        let now_duration = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_else(|_| Duration::from_secs(1));
        let created_at = u32::try_from(now_duration.as_secs()).unwrap_or(1).max(1);
        let scene = up::SNS_PHOTO_APP_TYPE;
        let file_type = up::SNS_PHOTO_FILE_TYPE;
        let selector = SnsNormalCdnRoute::ordinary_image_upload(scene, file_type);
        let direct = self.direct_cdn.is_some();

        let guard_cfg = current.clone();
        let (cdn_config, routes) = self
            .rpc
            .cdn_bootstrap_guarded(
                move |state, reply| {
                    let cfg =
                        wechat_ext_moments::decode_sns_normal_cdn_config(reply, state, selector)?;
                    let routes = direct
                        .then(|| up::decode_sns_cdn_routes(reply, state))
                        .transpose()?;
                    Ok((cfg, routes))
                },
                move || {
                    anyhow::ensure!(guard_cfg(), "Moments scope ended");
                    Ok(())
                },
            )
            .await?;
        anyhow::ensure!(current(), "Moments scope ended");

        let direct_scope = if let Some(direct_flag) = self.direct_cdn.clone() {
            let lease_for_cdn = self.client.account_lease()?;
            let check_cur = current.clone();
            Some(Arc::new(move || {
                lease_for_cdn.current() && direct_flag.load(Ordering::Acquire) && check_cur()
            }) as CdnFence)
        } else {
            None
        };
        let streams =
            crate::native_transport::bind_sns_cdn_streams(&cdn_config, &self.transport, direct_scope)?;

        let timeout = Duration::from_secs(30);
        let mut uploaded_medias = Vec::with_capacity(2);
        for (idx, item) in [&prepared.thumb, &prepared.cover].into_iter().enumerate() {
            anyhow::ensure!(current(), "Moments scope ended");
            let md5_hex = format!("{:x}", Md5::digest(&item.bytes));
            let (file_url, thumb_url) = if let Some(routes) = &routes {
                let asset = up::SnsUpload {
                    kind: up::SnsUploadKind::Photo,
                    data: item.bytes.clone(),
                    file_key: up::sns_photo_file_key(now_duration.as_millis() as u64, idx),
                    width: item.width,
                    height: item.height,
                    cover: None,
                };
                let receipt = up::upload_sns(routes, &asset, streams.as_ref(), timeout).await?;
                wechat_ext_moments::standard_upload_urls(receipt, item.bytes.len(), &md5_hex)?
            } else {
                let rsa_key = SnsCdnRsaPublicKey::default_sns_v1()?;
                let guard_up = current.clone();
                let upload_req = SnsUploadRequest {
                    task_id: format!("sns_bg_{}_{idx}", now_duration.as_millis()),
                    file_type,
                    app_type: scene,
                    header_selector: sns_upload_header_selector(scene, file_type),
                    file_mode: SnsCdnFileMode::Plaintext,
                    rsa_key,
                    data: item.bytes.clone(),
                    thumb_data: None,
                    thumb_file_type: None,
                    image_dimensions: Some((item.width, item.height)),
                    wx_msg_signature: None,
                    timeout,
                };
                let receipt = upload_sns_media_async(
                    &cdn_config,
                    &upload_req,
                    streams.as_ref(),
                    self.transport.clock.as_ref(),
                    |_, _| {
                        anyhow::ensure!(guard_up(), "Moments scope ended");
                        Ok(())
                    },
                )
                .await?;
                (receipt.file_url, receipt.thumb_url)
            };
            uploaded_medias.push(up::PostMedia::new(
                file_url.clone(),
                thumb_url.unwrap_or_else(|| file_url.clone()),
                md5_hex,
                (item.width, item.height),
                item.bytes.len() as u64,
            ));
        }
        anyhow::ensure!(current() && uploaded_medias.len() == 2, "Moments scope ended");
        let cover_media = uploaded_medias.pop().unwrap();
        let thumb_media = uploaded_medias.pop().unwrap();
        let cover_url = cover_media.url.clone();
        let content = up::PostContent::Cover {
            thumb: thumb_media,
            cover: cover_media,
            offset: 0,
        };
        let client_id = up::post_client_id(created_at, &content);
        let guard_post = current.clone();
        let cover_object_id = self
            .rpc
            .call_cgi_guarded(
                move |state| {
                    let obj = up::PostObject::new(
                        state.own_username.clone(),
                        created_at,
                        String::new(),
                        content,
                    );
                    let req = up::PostRequest::new(
                        obj,
                        client_id,
                        up::PostVisibility::Everyone,
                        Vec::new(),
                    );
                    Ok((
                        up::POST_CGI,
                        std::borrow::Cow::Borrowed(up::POST_PATH),
                        up::post_request(state, &req)?,
                    ))
                },
                |_, reply| wechat_ext_moments::decode_cover_post_response(reply),
                move || {
                    anyhow::ensure!(guard_post(), "Moments scope ended");
                    Ok(())
                },
            )
            .await?;

        Ok((cover_url, cover_object_id))
    }
}

fn upload_outcome(error: &anyhow::Error) -> (&'static str, &'static str) {
    use wechat_ext_moments::SnsUploadError;
    use wechat_protocol::{CdnHttpStatus, Service, ServiceRejected};
    if CdnHttpStatus::find(error).is_some_and(|s| s.is_refusal())
        || ServiceRejected::find(error).is_some_and(|s| s.service == Service::CdnUpload)
        || matches!(
            error.downcast_ref::<SnsUploadError>(),
            Some(SnsUploadError::ServerRejected(_))
        )
    {
        ("rejected", "media_upload_rejected")
    } else if matches!(
        error.downcast_ref::<SnsUploadError>(),
        Some(SnsUploadError::ConnectFailed)
    ) || error.is::<wechat_protocol::NativeRequestNotSubmitted>()
    {
        ("not_submitted", "media_upload_failed")
    } else {
        ("needs_review", "media_upload_uncertain")
    }
}

#[cfg(test)]
#[test]
fn moments_upload_classification_keeps_ambiguous_writes_locked() {
    for (status, expected) in [
        (400, "rejected"),
        (499, "rejected"),
        (500, "needs_review"),
        (503, "needs_review"),
    ] {
        let err = anyhow::Error::new(wechat_protocol::CdnHttpStatus { status }).context("upload");
        assert_eq!(upload_outcome(&err).0, expected);
    }
    let service = |s| anyhow::Error::new(wechat_protocol::ServiceRejected::new(s, -1));
    assert_eq!(
        upload_outcome(&service(wechat_protocol::Service::CdnUpload)).0,
        "rejected"
    );
    assert_eq!(
        upload_outcome(&service(wechat_protocol::Service::CdnDownload)).0,
        "needs_review"
    );
    use wechat_ext_moments::SnsUploadError::*;
    for e in [
        Timeout,
        StreamClosed,
        Incomplete,
        InvalidResponse,
        ControlSignal,
    ] {
        assert_eq!(
            upload_outcome(&anyhow::Error::new(e).context("upload")).0,
            "needs_review"
        );
    }
    assert_eq!(upload_outcome(&ConnectFailed.into()).0, "not_submitted");
    assert_eq!(upload_outcome(&ServerRejected(-1).into()).0, "rejected");
    assert_eq!(
        upload_outcome(&anyhow::anyhow!("HTTP 403")).0,
        "needs_review"
    );
}
