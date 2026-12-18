//! Guarded Moments RPC client backed by [`wechat_ext_rpc::ExtensionRpcSession`].

use crate::cdn_config::{decode_sns_normal_cdn_config, SnsNormalCdnRoute};
use crate::{
    self as moments, MomentAction, MomentPost, MomentPostIntent, MomentReplyTarget, MomentsPage,
    MomentsSyncBatch, MomentsSyncWireMode, MomentsUserPage, SnsUploadReceipt, SnsUploadRequest,
    TimelineCursor, UserPageCursor,
};
use anyhow::Result;
use std::borrow::Cow;
use wechat_ext_rpc::ExtensionRpcSession;
use wechat_protocol::media::CdnConfig;
use wechat_protocol::moments as upstream;

pub struct MomentsRpcClient<'a> {
    rpc: &'a ExtensionRpcSession,
}

impl<'a> MomentsRpcClient<'a> {
    pub fn new(rpc: &'a ExtensionRpcSession) -> Self {
        Self { rpc }
    }

    pub async fn moments_sync_guarded<F>(
        &self,
        key: Vec<u8>,
        before_submit: F,
    ) -> Result<MomentsSyncBatch>
    where
        F: FnOnce() -> Result<()>,
    {
        self.moments_sync_with_mode_guarded(
            key,
            MomentsSyncWireMode::StandardEmptyKey,
            before_submit,
        )
        .await
    }

    pub async fn moments_sync_with_mode_guarded<F>(
        &self,
        key: impl AsRef<[u8]>,
        mode: MomentsSyncWireMode,
        before_submit: F,
    ) -> Result<MomentsSyncBatch>
    where
        F: FnOnce() -> Result<()>,
    {
        let key = key.as_ref();
        self.rpc
            .call_cgi_guarded(
                move |state| {
                    Ok((
                        upstream::SYNC_CGI,
                        Cow::Borrowed(upstream::SYNC_PATH),
                        moments::moments_sync_request_with_mode(state, key, mode)?,
                    ))
                },
                move |_, reply| moments::decode_moments_sync(reply, key),
                before_submit,
            )
            .await
    }

    pub async fn moments_timeline_guarded<F>(
        &self,
        cursor: TimelineCursor,
        ad_json: String,
        before_submit: F,
    ) -> Result<MomentsPage>
    where
        F: FnOnce() -> Result<()>,
    {
        let prior = cursor.clone();
        self.rpc
            .call_cgi_guarded(
                move |state| {
                    Ok((
                        upstream::TIMELINE_CGI,
                        Cow::Borrowed(upstream::TIMELINE_PATH),
                        moments::timeline_request(state, &cursor, &ad_json)?,
                    ))
                },
                move |state, reply| moments::decode_timeline(reply, &prior, &state.own_username),
                before_submit,
            )
            .await
    }

    pub async fn moments_user_page_guarded<F>(
        &self,
        username: String,
        cursor: UserPageCursor,
        before_submit: F,
    ) -> Result<MomentsUserPage>
    where
        F: FnOnce() -> Result<()>,
    {
        let prior = cursor.clone();
        self.rpc
            .call_cgi_guarded(
                move |state| {
                    Ok((
                        upstream::USER_PAGE_CGI,
                        Cow::Borrowed(upstream::USER_PAGE_PATH),
                        moments::user_page_request(state, &username, &cursor)?,
                    ))
                },
                move |state, reply| moments::decode_user_page(reply, &prior, &state.own_username),
                before_submit,
            )
            .await
    }

    pub async fn moments_detail_or_deleted_guarded<F>(
        &self,
        id: u64,
        before_submit: F,
    ) -> Result<Option<MomentPost>>
    where
        F: FnOnce() -> Result<()>,
    {
        self.rpc
            .call_cgi_guarded(
                move |state| {
                    Ok((
                        upstream::OBJECT_DETAIL_CGI,
                        Cow::Borrowed(upstream::OBJECT_DETAIL_PATH),
                        moments::detail_request(state, id)?,
                    ))
                },
                move |state, reply| {
                    moments::decode_detail_or_deleted(reply, id, &state.own_username)
                },
                before_submit,
            )
            .await
    }

    pub async fn moments_detail_guarded<F>(&self, id: u64, before_submit: F) -> Result<MomentPost>
    where
        F: FnOnce() -> Result<()>,
    {
        self.rpc
            .call_cgi_guarded(
                move |state| {
                    Ok((
                        upstream::OBJECT_DETAIL_CGI,
                        Cow::Borrowed(upstream::OBJECT_DETAIL_PATH),
                        moments::detail_request(state, id)?,
                    ))
                },
                move |state, reply| moments::decode_detail(reply, id, &state.own_username),
                before_submit,
            )
            .await
    }

    #[allow(clippy::too_many_arguments)]
    pub async fn moments_action_guarded<F>(
        &self,
        id: u64,
        publisher: String,
        display: String,
        content: String,
        action_type: u32,
        created_at: u32,
        sequence: u64,
        before_submit: F,
    ) -> Result<Option<MomentPost>>
    where
        F: FnOnce() -> Result<()>,
    {
        self.rpc
            .call_cgi_guarded(
                move |state| {
                    Ok((
                        upstream::COMMENT_CGI,
                        Cow::Borrowed(upstream::COMMENT_PATH),
                        moments::action_request(
                            state,
                            &MomentAction {
                                object_id: id,
                                publisher: &publisher,
                                own_display_name: &display,
                                content: &content,
                                action_type,
                                created_at,
                                sequence,
                                reply_to: None,
                            },
                        )?,
                    ))
                },
                move |state, reply| moments::decode_comment_reply(reply, id, &state.own_username),
                before_submit,
            )
            .await
    }

    #[allow(clippy::too_many_arguments)]
    pub async fn moments_emoji_comment_guarded<F>(
        &self,
        id: u64,
        publisher: String,
        display: String,
        content: String,
        emoji_md5: String,
        emoji_desc: String,
        created_at: u32,
        sequence: u64,
        before_submit: F,
    ) -> Result<Option<MomentPost>>
    where
        F: FnOnce() -> Result<()>,
    {
        self.rpc
            .call_cgi_guarded(
                move |state| {
                    Ok((
                        upstream::COMMENT_CGI,
                        Cow::Borrowed(upstream::COMMENT_PATH),
                        moments::emoji_comment_request(
                            state,
                            &MomentAction {
                                object_id: id,
                                publisher: &publisher,
                                own_display_name: &display,
                                content: &content,
                                action_type: 2,
                                created_at,
                                sequence,
                                reply_to: None,
                            },
                            &moments::MomentCommentEmojiInput {
                                md5: &emoji_md5,
                                desc: &emoji_desc,
                                width: 120,
                                height: 120,
                                size: 0,
                            },
                        )?,
                    ))
                },
                move |state, reply| moments::decode_comment_reply(reply, id, &state.own_username),
                before_submit,
            )
            .await
    }

    #[allow(clippy::too_many_arguments)]
    pub async fn moments_reply_comment_guarded<F>(
        &self,
        id: u64,
        publisher: String,
        display: String,
        content: String,
        target: MomentReplyTarget,
        created_at: u32,
        sequence: u64,
        before_submit: F,
    ) -> Result<Option<MomentPost>>
    where
        F: FnOnce() -> Result<()>,
    {
        self.rpc
            .call_cgi_guarded(
                move |state| {
                    Ok((
                        upstream::COMMENT_CGI,
                        Cow::Borrowed(upstream::COMMENT_PATH),
                        moments::action_request(
                            state,
                            &MomentAction {
                                object_id: id,
                                publisher: &publisher,
                                own_display_name: &display,
                                content: &content,
                                action_type: 2,
                                created_at,
                                sequence,
                                reply_to: Some(target),
                            },
                        )?,
                    ))
                },
                move |state, reply| moments::decode_comment_reply(reply, id, &state.own_username),
                before_submit,
            )
            .await
    }

    pub async fn moments_delete_own_post_guarded<F>(
        &self,
        selected: MomentPost,
        before_submit: F,
    ) -> Result<()>
    where
        F: FnOnce() -> Result<()>,
    {
        self.rpc
            .call_cgi_guarded(
                move |state| {
                    Ok((
                        upstream::OBJECT_OP_CGI,
                        Cow::Borrowed(upstream::OBJECT_OP_PATH),
                        moments::delete_own_post_request(state, &selected)?,
                    ))
                },
                move |_, reply| moments::decode_operation(reply),
                before_submit,
            )
            .await
    }

    pub async fn moments_sns_cdn_config_guarded<F>(
        &self,
        route: SnsNormalCdnRoute,
        before_submit: F,
    ) -> Result<CdnConfig>
    where
        F: FnOnce() -> Result<()>,
    {
        self.rpc
            .cdn_bootstrap_guarded(
                move |state, reply| decode_sns_normal_cdn_config(reply, state, route),
                before_submit,
            )
            .await
    }

    pub async fn moments_upload_media_guarded<F, G>(
        &self,
        route: SnsNormalCdnRoute,
        request: SnsUploadRequest,
        before_config: F,
        before_chunk: G,
    ) -> Result<SnsUploadReceipt>
    where
        F: FnOnce() -> Result<()>,
        G: FnMut(u64, u64) -> Result<()>,
    {
        let config = self
            .moments_sns_cdn_config_guarded(route, before_config)
            .await?;
        let transport = self.rpc.transport();
        moments::upload_sns_media_async(
            &config,
            &request,
            transport.streams.as_ref(),
            transport.clock.as_ref(),
            before_chunk,
        )
        .await
    }

    pub async fn moments_post_guarded<F>(
        &self,
        intent: MomentPostIntent,
        before_submit: F,
    ) -> Result<MomentPost>
    where
        F: FnOnce() -> Result<()>,
    {
        self.rpc
            .call_cgi_guarded(
                move |state| {
                    Ok((
                        upstream::POST_CGI,
                        Cow::Borrowed(upstream::POST_PATH),
                        moments::post_request(state, &intent)?,
                    ))
                },
                move |state, reply| moments::decode_post_response(reply, &state.own_username),
                before_submit,
            )
            .await
    }

    pub async fn moments_post_cover_guarded<F>(
        &self,
        image: moments::MomentUploadedImage,
        created_at: u32,
        before_submit: F,
    ) -> Result<Option<String>>
    where
        F: FnOnce() -> Result<()>,
    {
        self.rpc
            .call_cgi_guarded(
                move |state| {
                    Ok((
                        upstream::POST_CGI,
                        Cow::Borrowed(upstream::POST_PATH),
                        moments::cover_post_request(state, &image, created_at)?,
                    ))
                },
                move |_, reply| moments::decode_cover_post_response(reply),
                before_submit,
            )
            .await
    }

    pub async fn moments_operation_guarded<F>(
        &self,
        id: u64,
        comment: Option<i32>,
        before_submit: F,
    ) -> Result<()>
    where
        F: FnOnce() -> Result<()>,
    {
        self.rpc
            .call_cgi_guarded(
                move |state| {
                    Ok((
                        upstream::OBJECT_OP_CGI,
                        Cow::Borrowed(upstream::OBJECT_OP_PATH),
                        moments::operation_request(state, id, comment)?,
                    ))
                },
                move |_, reply| moments::decode_operation(reply),
                before_submit,
            )
            .await
    }
}
