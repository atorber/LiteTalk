//! Pre-submit guard wrappers over upstream `wechat_protocol::NativeClient`
//! async operations, enforcing `AccountLease::current()` and tagging any
//! pre-submit rejection with `NativeRequestNotSubmitted`.

use anyhow::{anyhow, ensure, Result};
use wechat_ext_compat::contact_ops::thread_preference_flags;
use wechat_protocol::{
    contact_notification_request, contact_pinning_requests, contact_privacy_request,
    contact_sync::ContactSyncBatch,
    custom_stickers::{
        custom_sticker_list_request, decode_custom_stickers, CustomStickerMutation,
        CustomStickerPage,
    },
    decode_contact_privacy_reply, decode_group_mutation,
    file_upload::FileUploadReservation,
    group_mutation_requests,
    media::{CdnConfig, LargeCdnRoute, UploadedImage, UploadedMedia, UploadedVideo},
    media_send::{MediaQuote, MediaSendOptions, MediaSendResult},
    pat::{pat_client_id, SendPatResponse},
    sticker_send::{decode_sticker_send_acknowledgement, StickerChunkSize, StickerSendChunk},
    sticker_upload::StickerUploadAcknowledgement,
    wire::ContactRecord,
    AcceptContactRequest, AppAttachChunk, AppAttachRequest, AsyncPushConnection, ChannelsMedia,
    ChannelsPage, ChannelsPost, ChannelsTicket, ContactLookup, ContactPrivacyReply,
    ContactPrivacySettings, ContactRequestReply, ContactRpc, ContactSearchResult, GroupMutation,
    GroupMutationReply, Heartbeat, InitContactPage, MessageRecall, MessageRecallReply,
    NativeClient, NativeRequestNotSubmitted, RoomRoster, SendContactRequest,
    SessionReadNotification, SessionReadReply, SyncBatch, VoiceChunk,
};

fn tag_not_submitted(err: anyhow::Error) -> anyhow::Error {
    if err.downcast_ref::<NativeRequestNotSubmitted>().is_some() {
        err
    } else {
        err.context(NativeRequestNotSubmitted)
    }
}

fn check_guard(client: &NativeClient, before_submit: impl FnOnce() -> Result<()>) -> Result<()> {
    let lease = client.account_lease().map_err(tag_not_submitted)?;
    ensure!(
        lease.current(),
        anyhow!(NativeRequestNotSubmitted).context("Account lease is no longer current")
    );
    before_submit().map_err(tag_not_submitted)
}

#[allow(async_fn_in_trait, clippy::too_many_arguments)]
pub trait NativeClientGuardedExt {
    async fn sync_guarded<F: FnOnce() -> Result<()>>(
        &self,
        cursor: &[u8],
        before_submit: F,
    ) -> Result<SyncBatch>;
    async fn sync_scene_guarded<F: FnOnce() -> Result<()>>(
        &self,
        cursor: &[u8],
        scene: u32,
        before_submit: F,
    ) -> Result<SyncBatch>;
    async fn heartbeat_guarded<F: FnOnce() -> Result<()>>(
        &self,
        cursor: &[u8],
        before_submit: F,
    ) -> Result<Heartbeat>;
    async fn lookup_contacts_guarded<F: FnOnce() -> Result<()>>(
        &self,
        usernames: &[String],
        before_submit: F,
    ) -> Result<ContactLookup>;
    async fn lookup_room_guarded<F: FnOnce() -> Result<()>>(
        &self,
        room_id: &str,
        version: u32,
        before_submit: F,
    ) -> Result<RoomRoster>;
    async fn init_contacts_guarded<F: FnOnce() -> Result<()>>(
        &self,
        contact_sequence: u32,
        room_sequence: u32,
        before_submit: F,
    ) -> Result<InitContactPage>;
    async fn contact_sync_guarded<F: FnOnce() -> Result<()>>(
        &self,
        cursor: &[u8],
        message_cursor: &[u8],
        scene: wechat_protocol::openim::ContactSyncScene,
        notify: u64,
        before_submit: F,
    ) -> Result<ContactSyncBatch>;
    async fn cdn_config_guarded<F: FnOnce() -> Result<()>>(
        &self,
        before_submit: F,
    ) -> Result<CdnConfig>;
    async fn large_cdn_config_guarded<F: FnOnce() -> Result<()>>(
        &self,
        route: LargeCdnRoute,
        before_submit: F,
    ) -> Result<CdnConfig>;
    async fn group_detail_guarded<F: FnOnce() -> Result<()>>(
        &self,
        group_id: &str,
        before_submit: F,
    ) -> Result<wechat_protocol::GroupDetail>;
    async fn lookup_openim_contact_raw_guarded<F: FnOnce() -> Result<()>>(
        &self,
        username: &str,
        room: Option<&str>,
        ticket: Option<&str>,
        before_submit: F,
    ) -> Result<Vec<u8>>;
    async fn download_app_attach_chunk_guarded<F: FnOnce() -> Result<()>>(
        &self,
        request: &AppAttachRequest,
        before_submit: F,
    ) -> Result<AppAttachChunk>;
    async fn download_voice_chunk_guarded<F: FnOnce() -> Result<()>>(
        &self,
        server_message_id: u64,
        total_length: u32,
        offset: u32,
        before_submit: F,
    ) -> Result<VoiceChunk>;
    async fn channels_ticket_guarded<F: FnOnce() -> Result<()>>(
        &self,
        before_submit: F,
    ) -> Result<ChannelsTicket>;
    async fn channels_page_guarded<F: FnOnce() -> Result<()>>(
        &self,
        post: &ChannelsPost,
        before_submit: F,
    ) -> Result<ChannelsPage>;
    async fn channels_media_guarded<F: FnOnce() -> Result<()>>(
        &self,
        post: &ChannelsPost,
        ticket: &ChannelsTicket,
        page: &ChannelsPage,
        before_submit: F,
    ) -> Result<ChannelsMedia>;
    async fn acquire_sticker_pack_guarded<F: FnOnce() -> Result<()>>(
        &self,
        id: &str,
        before_submit: F,
    ) -> Result<Vec<u8>>;
    async fn upload_sticker_chunk_guarded<F: FnOnce() -> Result<()>>(
        &self,
        source: &[u8],
        offset: u32,
        before_submit: F,
    ) -> Result<StickerUploadAcknowledgement>;
    async fn mutate_custom_sticker_guarded<F: FnOnce() -> Result<()>>(
        &self,
        id: &str,
        action: &CustomStickerMutation,
        before_submit: F,
    ) -> Result<Vec<u8>>;
    async fn custom_sticker_page_guarded<F: FnOnce() -> Result<()>>(
        &self,
        index: u32,
        cursor: &[u8],
        before_submit: F,
    ) -> Result<CustomStickerPage>;
    async fn set_sticker_pack_membership_guarded<F: FnOnce() -> Result<()>>(
        &self,
        id: &str,
        added: bool,
        before_submit: F,
    ) -> Result<Vec<u8>>;
    async fn send_sticker_chunk_raw_guarded<F: FnOnce() -> Result<()>>(
        &self,
        chunk: &StickerSendChunk<'_>,
        before_submit: F,
    ) -> Result<Vec<u8>>;
    async fn send_sticker_guarded<F: FnMut() -> Result<()>>(
        &self,
        recipient: &str,
        client_id: &str,
        gif: &[u8],
        before_submit: F,
    ) -> Result<String>;
    async fn send_sticker_with_quote_guarded<F: FnMut() -> Result<()>>(
        &self,
        recipient: &str,
        client_id: &str,
        gif: &[u8],
        quote: Option<MediaQuote>,
        before_submit: F,
    ) -> Result<String>;
    async fn send_ordinary_file_guarded<F: FnOnce() -> Result<()>>(
        &self,
        destination: &str,
        client_id: &str,
        created_at: u32,
        upload: &UploadedMedia,
        before_submit: F,
    ) -> Result<MediaSendResult>;
    async fn send_reserved_file_guarded<F: FnOnce() -> Result<()>>(
        &self,
        destination: &str,
        client_id: &str,
        created_at: u32,
        upload: &UploadedMedia,
        reservation: &FileUploadReservation,
        before_submit: F,
    ) -> Result<MediaSendResult>;
    async fn send_image_guarded<F: FnOnce() -> Result<()>>(
        &self,
        destination: &str,
        client_id: &str,
        upload: &UploadedImage,
        before_submit: F,
    ) -> Result<MediaSendResult>;
    async fn send_image_with_options_guarded<F: FnOnce() -> Result<()>>(
        &self,
        destination: &str,
        client_id: &str,
        upload: &UploadedImage,
        options: MediaSendOptions,
        before_submit: F,
    ) -> Result<MediaSendResult>;
    async fn send_video_guarded<F: FnOnce() -> Result<()>>(
        &self,
        destination: &str,
        client_id: &str,
        upload: &UploadedVideo,
        play_seconds: u32,
        before_submit: F,
    ) -> Result<MediaSendResult>;
    async fn send_video_with_options_guarded<F: FnOnce() -> Result<()>>(
        &self,
        destination: &str,
        client_id: &str,
        upload: &UploadedVideo,
        play_seconds: u32,
        options: MediaSendOptions,
        before_submit: F,
    ) -> Result<MediaSendResult>;
    async fn send_voice_guarded<F: FnOnce() -> Result<()>>(
        &self,
        destination: &str,
        client_id: &str,
        created_at: u32,
        duration_ms: u32,
        encoded: &[u8],
        before_submit: F,
    ) -> Result<MediaSendResult>;
    async fn send_voice_with_quote_guarded<F: FnOnce() -> Result<()>>(
        &self,
        destination: &str,
        client_id: &str,
        created_at: u32,
        duration_ms: u32,
        encoded: &[u8],
        quote: Option<MediaQuote>,
        before_submit: F,
    ) -> Result<MediaSendResult>;
    async fn send_share_guarded<F: FnOnce() -> Result<()>>(
        &self,
        destination: &str,
        client_id: &str,
        created_at: u32,
        content: &str,
        before_submit: F,
    ) -> Result<MediaSendResult>;
    async fn send_quote_guarded<F: FnOnce() -> Result<()>>(
        &self,
        destination: &str,
        client_id: &str,
        created_at: u32,
        content: &str,
        source: Option<&str>,
        before_submit: F,
    ) -> Result<MediaSendResult>;
    async fn reserve_file_upload_guarded<F: FnOnce() -> Result<()>>(
        &self,
        destination: &str,
        progress_client_id: &str,
        file_name: &str,
        plaintext_bytes: usize,
        md5: &str,
        before_submit: F,
    ) -> Result<FileUploadReservation>;
    async fn renew_session_guarded<F: FnOnce() -> Result<()>>(
        &self,
        computer_name: &str,
        before_submit: F,
    ) -> Result<()>;
    async fn remove_contact_guarded<F: FnOnce() -> Result<()>>(
        &self,
        username: &str,
        before_submit: F,
    ) -> Result<GroupMutationReply>;
    async fn recall_message_guarded<F: FnOnce() -> Result<()>>(
        &self,
        request: &MessageRecall,
        before_submit: F,
    ) -> Result<MessageRecallReply>;
    async fn notify_read_session_guarded<F: FnOnce() -> Result<()>>(
        &self,
        notification: &SessionReadNotification,
        before_submit: F,
    ) -> Result<SessionReadReply>;
    async fn notify_moment_notices_read_guarded<F: FnOnce() -> Result<()>>(
        &self,
        notification: &wechat_protocol::MomentNoticesReadNotification,
        before_submit: F,
    ) -> Result<SessionReadReply>;
    async fn search_contact_guarded<F: FnOnce() -> Result<()>>(
        &self,
        query: &str,
        before_submit: F,
    ) -> Result<ContactSearchResult>;
    async fn send_contact_request_guarded<F: FnOnce() -> Result<()>>(
        &self,
        input: &SendContactRequest,
        before_submit: F,
    ) -> Result<ContactRequestReply>;
    async fn accept_contact_request_guarded<F: FnOnce() -> Result<()>>(
        &self,
        input: &AcceptContactRequest,
        before_submit: F,
    ) -> Result<ContactRequestReply>;
    async fn contact_rpc_raw_guarded<F: FnOnce() -> Result<()>>(
        &self,
        request: &ContactRpc,
        before_submit: F,
    ) -> Result<Vec<u8>>;
    async fn create_chatroom_guarded<F: FnOnce() -> Result<()>>(
        &self,
        members: &[String],
        name: Option<&str>,
        before_submit: F,
    ) -> Result<GroupMutationReply>;
    async fn edit_chatroom_guarded<F: FnOnce() -> Result<()>>(
        &self,
        action: &GroupMutation,
        before_submit: F,
    ) -> Result<GroupMutationReply>;
    async fn leave_chatroom_guarded<F: Fn() -> Result<()>>(
        &self,
        room: &str,
        before_step: F,
    ) -> Result<GroupMutationReply>;
    async fn set_thread_preference_guarded<F: Fn() -> Result<()>>(
        &self,
        record: &ContactRecord,
        action: &GroupMutation,
        before_step: F,
    ) -> Result<GroupMutationReply>;
    async fn update_contact_privacy_guarded<F: FnOnce() -> Result<()>>(
        &self,
        username: &str,
        before: ContactPrivacySettings,
        after: ContactPrivacySettings,
        before_submit: F,
    ) -> Result<ContactPrivacyReply>;
    async fn send_pat_guarded<F: FnOnce() -> Result<()>>(
        &self,
        chat_username: &str,
        patted_username: &str,
        ref_create_time: u64,
        ref_local_id: u64,
        now_ms: u64,
        before_submit: F,
    ) -> Result<SendPatResponse>;
    async fn send_app_msg_with_source_guarded<F: FnOnce() -> Result<()>>(
        &self,
        params: &wechat_protocol::forward::AppMsgSendParams,
        msg_source: Option<&str>,
        before_submit: F,
    ) -> Result<wechat_protocol::forward::AppMsgSendReply>;
}

impl NativeClientGuardedExt for NativeClient {
    async fn sync_guarded<F: FnOnce() -> Result<()>>(
        &self,
        cursor: &[u8],
        before_submit: F,
    ) -> Result<SyncBatch> {
        check_guard(self, before_submit)?;
        self.sync(cursor).await
    }

    async fn sync_scene_guarded<F: FnOnce() -> Result<()>>(
        &self,
        cursor: &[u8],
        scene: u32,
        before_submit: F,
    ) -> Result<SyncBatch> {
        check_guard(self, before_submit)?;
        self.sync_scene(cursor, scene).await
    }

    async fn heartbeat_guarded<F: FnOnce() -> Result<()>>(
        &self,
        cursor: &[u8],
        before_submit: F,
    ) -> Result<Heartbeat> {
        check_guard(self, before_submit)?;
        self.heartbeat(cursor).await
    }

    async fn lookup_contacts_guarded<F: FnOnce() -> Result<()>>(
        &self,
        usernames: &[String],
        before_submit: F,
    ) -> Result<ContactLookup> {
        check_guard(self, before_submit)?;
        self.lookup_contacts(usernames).await
    }

    async fn lookup_room_guarded<F: FnOnce() -> Result<()>>(
        &self,
        room_id: &str,
        version: u32,
        before_submit: F,
    ) -> Result<RoomRoster> {
        check_guard(self, before_submit)?;
        self.lookup_room(room_id, version).await
    }

    async fn init_contacts_guarded<F: FnOnce() -> Result<()>>(
        &self,
        contact_sequence: u32,
        room_sequence: u32,
        before_submit: F,
    ) -> Result<InitContactPage> {
        check_guard(self, before_submit)?;
        self.init_contacts(contact_sequence, room_sequence).await
    }

    async fn contact_sync_guarded<F: FnOnce() -> Result<()>>(
        &self,
        cursor: &[u8],
        message_cursor: &[u8],
        scene: wechat_protocol::openim::ContactSyncScene,
        notify: u64,
        before_submit: F,
    ) -> Result<ContactSyncBatch> {
        let state = self.export_account_state().map_err(tag_not_submitted)?;
        let request = wechat_protocol::contact_sync::sync_request(
            &state,
            scene,
            notify,
            cursor,
            message_cursor,
        )
        .map_err(tag_not_submitted)?;
        let raw = self
            .contact_rpc_raw_guarded(&request, before_submit)
            .await?;
        wechat_protocol::contact_sync::decode(&raw)
    }

    async fn cdn_config_guarded<F: FnOnce() -> Result<()>>(
        &self,
        before_submit: F,
    ) -> Result<CdnConfig> {
        check_guard(self, before_submit)?;
        self.cdn_config().await
    }

    async fn large_cdn_config_guarded<F: FnOnce() -> Result<()>>(
        &self,
        route: LargeCdnRoute,
        before_submit: F,
    ) -> Result<CdnConfig> {
        check_guard(self, before_submit)?;
        self.large_cdn_config(route).await
    }

    async fn group_detail_guarded<F: FnOnce() -> Result<()>>(
        &self,
        group_id: &str,
        before_submit: F,
    ) -> Result<wechat_protocol::GroupDetail> {
        check_guard(self, before_submit)?;
        let raw = self.group_detail_raw(group_id).await?;
        wechat_protocol::decode_group_detail(&raw, group_id)
    }

    async fn lookup_openim_contact_raw_guarded<F: FnOnce() -> Result<()>>(
        &self,
        username: &str,
        room: Option<&str>,
        ticket: Option<&str>,
        before_submit: F,
    ) -> Result<Vec<u8>> {
        check_guard(self, before_submit)?;
        self.lookup_openim_contact_raw(username, room, ticket).await
    }

    async fn download_app_attach_chunk_guarded<F: FnOnce() -> Result<()>>(
        &self,
        request: &AppAttachRequest,
        before_submit: F,
    ) -> Result<AppAttachChunk> {
        check_guard(self, before_submit)?;
        self.download_app_attach_chunk(request).await
    }

    async fn download_voice_chunk_guarded<F: FnOnce() -> Result<()>>(
        &self,
        server_message_id: u64,
        total_length: u32,
        offset: u32,
        before_submit: F,
    ) -> Result<VoiceChunk> {
        check_guard(self, before_submit)?;
        self.download_voice_chunk(server_message_id, total_length, offset)
            .await
    }

    async fn channels_ticket_guarded<F: FnOnce() -> Result<()>>(
        &self,
        before_submit: F,
    ) -> Result<ChannelsTicket> {
        check_guard(self, before_submit)?;
        self.channels_ticket().await
    }

    async fn channels_page_guarded<F: FnOnce() -> Result<()>>(
        &self,
        post: &ChannelsPost,
        before_submit: F,
    ) -> Result<ChannelsPage> {
        check_guard(self, before_submit)?;
        self.channels_page(post).await
    }

    async fn channels_media_guarded<F: FnOnce() -> Result<()>>(
        &self,
        post: &ChannelsPost,
        ticket: &ChannelsTicket,
        page: &ChannelsPage,
        before_submit: F,
    ) -> Result<ChannelsMedia> {
        check_guard(self, before_submit)?;
        self.channels_media(post, ticket, page).await
    }

    async fn acquire_sticker_pack_guarded<F: FnOnce() -> Result<()>>(
        &self,
        id: &str,
        before_submit: F,
    ) -> Result<Vec<u8>> {
        check_guard(self, before_submit)?;
        self.sticker_pack_acquisition_raw(id).await
    }

    async fn upload_sticker_chunk_guarded<F: FnOnce() -> Result<()>>(
        &self,
        source: &[u8],
        offset: u32,
        before_submit: F,
    ) -> Result<StickerUploadAcknowledgement> {
        check_guard(self, before_submit)?;
        self.upload_sticker_chunk(source, offset).await
    }

    async fn mutate_custom_sticker_guarded<F: FnOnce() -> Result<()>>(
        &self,
        id: &str,
        action: &CustomStickerMutation,
        before_submit: F,
    ) -> Result<Vec<u8>> {
        check_guard(self, before_submit)?;
        self.mutate_custom_sticker(id, action).await
    }

    async fn custom_sticker_page_guarded<F: FnOnce() -> Result<()>>(
        &self,
        index: u32,
        cursor: &[u8],
        before_submit: F,
    ) -> Result<CustomStickerPage> {
        check_guard(self, before_submit)?;
        let req = custom_sticker_list_request(index, cursor)?;
        let raw = self.custom_stickers_raw(&req).await?;
        decode_custom_stickers(&raw)
    }

    async fn set_sticker_pack_membership_guarded<F: FnOnce() -> Result<()>>(
        &self,
        id: &str,
        added: bool,
        before_submit: F,
    ) -> Result<Vec<u8>> {
        check_guard(self, before_submit)?;
        self.set_sticker_pack_membership_raw(id, added).await
    }

    async fn send_sticker_chunk_raw_guarded<F: FnOnce() -> Result<()>>(
        &self,
        chunk: &StickerSendChunk<'_>,
        before_submit: F,
    ) -> Result<Vec<u8>> {
        check_guard(self, before_submit)?;
        self.send_sticker_chunk_raw(chunk).await
    }

    async fn send_sticker_guarded<F: FnMut() -> Result<()>>(
        &self,
        recipient: &str,
        client_id: &str,
        gif: &[u8],
        before_submit: F,
    ) -> Result<String> {
        self.send_sticker_with_quote_guarded(recipient, client_id, gif, None, before_submit)
            .await
    }

    async fn send_sticker_with_quote_guarded<F: FnMut() -> Result<()>>(
        &self,
        recipient: &str,
        client_id: &str,
        gif: &[u8],
        quote: Option<MediaQuote>,
        mut before_submit: F,
    ) -> Result<String> {
        use md5::{Digest, Md5};
        ensure!(
            matches!(
                wechat_media::inspect_image(gif)?.content_type.as_str(),
                "image/gif" | "image/png" | "image/jpeg" | "image/x-wxgf"
            ),
            "Expected an original GIF, PNG, JPEG, or WXGF sticker"
        );
        let md5 = hex::encode(Md5::digest(gif));
        let mut offset = 0u32;
        let mut probe = true;
        let mut last_server_id = String::new();
        while probe || (offset as usize) < gif.len() {
            check_guard(self, &mut before_submit)?;
            let chunk = StickerSendChunk {
                id: &md5,
                recipient,
                client_id,
                source: gif,
                offset,
                probe,
            };
            let raw = self.send_sticker_chunk_with_quote_raw(&chunk, quote.clone()).await?;
            let ack = decode_sticker_send_acknowledgement(&raw, &chunk)?;
            if let Some(id) = ack.server_id {
                last_server_id = id;
            }
            if ack.next_offset as usize >= gif.len() {
                ensure!(!last_server_id.is_empty(), "Missing sticker receipt");
                return Ok(last_server_id);
            }
            probe = false;
            offset = ack.next_offset;
        }
        Ok(last_server_id)
    }

    async fn send_ordinary_file_guarded<F: FnOnce() -> Result<()>>(
        &self,
        destination: &str,
        client_id: &str,
        created_at: u32,
        upload: &UploadedMedia,
        before_submit: F,
    ) -> Result<MediaSendResult> {
        check_guard(self, before_submit)?;
        self.send_file(destination, client_id, created_at, upload, None)
            .await
    }

    async fn send_reserved_file_guarded<F: FnOnce() -> Result<()>>(
        &self,
        destination: &str,
        client_id: &str,
        created_at: u32,
        upload: &UploadedMedia,
        reservation: &FileUploadReservation,
        before_submit: F,
    ) -> Result<MediaSendResult> {
        check_guard(self, before_submit)?;
        self.send_file(
            destination,
            client_id,
            created_at,
            upload,
            Some(reservation),
        )
        .await
    }

    async fn send_image_guarded<F: FnOnce() -> Result<()>>(
        &self,
        destination: &str,
        client_id: &str,
        upload: &UploadedImage,
        before_submit: F,
    ) -> Result<MediaSendResult> {
        check_guard(self, before_submit)?;
        self.send_image(destination, client_id, upload).await
    }

    async fn send_image_with_options_guarded<F: FnOnce() -> Result<()>>(
        &self,
        destination: &str,
        client_id: &str,
        upload: &UploadedImage,
        options: MediaSendOptions,
        before_submit: F,
    ) -> Result<MediaSendResult> {
        check_guard(self, before_submit)?;
        self.send_image_with_options(destination, client_id, upload, options)
            .await
    }

    async fn send_video_guarded<F: FnOnce() -> Result<()>>(
        &self,
        destination: &str,
        client_id: &str,
        upload: &UploadedVideo,
        play_seconds: u32,
        before_submit: F,
    ) -> Result<MediaSendResult> {
        check_guard(self, before_submit)?;
        self.send_video(destination, client_id, upload, play_seconds)
            .await
    }

    async fn send_video_with_options_guarded<F: FnOnce() -> Result<()>>(
        &self,
        destination: &str,
        client_id: &str,
        upload: &UploadedVideo,
        play_seconds: u32,
        options: MediaSendOptions,
        before_submit: F,
    ) -> Result<MediaSendResult> {
        check_guard(self, before_submit)?;
        self.send_video_with_options(destination, client_id, upload, play_seconds, options)
            .await
    }

    async fn send_voice_guarded<F: FnOnce() -> Result<()>>(
        &self,
        destination: &str,
        client_id: &str,
        created_at: u32,
        duration_ms: u32,
        encoded: &[u8],
        before_submit: F,
    ) -> Result<MediaSendResult> {
        check_guard(self, before_submit)?;
        self.send_voice(destination, client_id, created_at, duration_ms, encoded)
            .await
    }

    async fn send_voice_with_quote_guarded<F: FnOnce() -> Result<()>>(
        &self,
        destination: &str,
        client_id: &str,
        created_at: u32,
        duration_ms: u32,
        encoded: &[u8],
        quote: Option<MediaQuote>,
        before_submit: F,
    ) -> Result<MediaSendResult> {
        check_guard(self, before_submit)?;
        self.send_voice_with_quote(destination, client_id, created_at, duration_ms, encoded, quote)
            .await
    }

    async fn send_share_guarded<F: FnOnce() -> Result<()>>(
        &self,
        destination: &str,
        client_id: &str,
        created_at: u32,
        content: &str,
        before_submit: F,
    ) -> Result<MediaSendResult> {
        check_guard(self, before_submit)?;
        self.send_share(destination, client_id, created_at, content)
            .await
    }

    async fn send_quote_guarded<F: FnOnce() -> Result<()>>(
        &self,
        destination: &str,
        client_id: &str,
        created_at: u32,
        content: &str,
        source: Option<&str>,
        before_submit: F,
    ) -> Result<MediaSendResult> {
        check_guard(self, before_submit)?;
        self.send_quote(destination, client_id, created_at, content, source)
            .await
    }

    async fn reserve_file_upload_guarded<F: FnOnce() -> Result<()>>(
        &self,
        destination: &str,
        progress_client_id: &str,
        file_name: &str,
        plaintext_bytes: usize,
        md5: &str,
        before_submit: F,
    ) -> Result<FileUploadReservation> {
        check_guard(self, before_submit)?;
        self.reserve_file_upload(
            destination,
            progress_client_id,
            file_name,
            plaintext_bytes,
            md5,
        )
        .await
    }

    async fn renew_session_guarded<F: FnOnce() -> Result<()>>(
        &self,
        computer_name: &str,
        before_submit: F,
    ) -> Result<()> {
        check_guard(self, before_submit)?;
        self.renew_session(computer_name).await
    }

    async fn remove_contact_guarded<F: FnOnce() -> Result<()>>(
        &self,
        username: &str,
        before_submit: F,
    ) -> Result<GroupMutationReply> {
        check_guard(self, before_submit)?;
        self.remove_contact(username).await
    }

    async fn recall_message_guarded<F: FnOnce() -> Result<()>>(
        &self,
        request: &MessageRecall,
        before_submit: F,
    ) -> Result<MessageRecallReply> {
        check_guard(self, before_submit)?;
        self.recall_message(request).await
    }

    async fn notify_read_session_guarded<F: FnOnce() -> Result<()>>(
        &self,
        notification: &SessionReadNotification,
        before_submit: F,
    ) -> Result<SessionReadReply> {
        check_guard(self, before_submit)?;
        self.notify_read_session(notification).await
    }

    async fn notify_moment_notices_read_guarded<F: FnOnce() -> Result<()>>(
        &self,
        notification: &wechat_protocol::MomentNoticesReadNotification,
        before_submit: F,
    ) -> Result<SessionReadReply> {
        check_guard(self, before_submit)?;
        self.notify_moment_notices_read(notification).await
    }

    async fn search_contact_guarded<F: FnOnce() -> Result<()>>(
        &self,
        query: &str,
        before_submit: F,
    ) -> Result<ContactSearchResult> {
        check_guard(self, before_submit)?;
        self.search_contact(query).await
    }

    async fn send_contact_request_guarded<F: FnOnce() -> Result<()>>(
        &self,
        input: &SendContactRequest,
        before_submit: F,
    ) -> Result<ContactRequestReply> {
        check_guard(self, before_submit)?;
        self.send_contact_request(input).await
    }

    async fn accept_contact_request_guarded<F: FnOnce() -> Result<()>>(
        &self,
        input: &AcceptContactRequest,
        before_submit: F,
    ) -> Result<ContactRequestReply> {
        check_guard(self, before_submit)?;
        if input.target.username.ends_with("@openim") {
            let hide = input.privacy.as_ref().is_some_and(|p| p.hide_their_posts);
            ensure!(input.privacy.as_ref().is_none_or(|p| !p.chats_only && !p.hide_my_posts),
                tag_not_submitted(anyhow!("unsupported_wecom_privacy")));
            let request = wechat_protocol::openim::accept_request(
                &input.target.username, &input.target.ticket, hide,
            ).map_err(tag_not_submitted)?;
            return wechat_protocol::decode_contact_request(&self.contact_rpc_raw(&request).await?);
        }
        self.accept_contact_request(input).await
    }

    async fn contact_rpc_raw_guarded<F: FnOnce() -> Result<()>>(
        &self,
        request: &ContactRpc,
        before_submit: F,
    ) -> Result<Vec<u8>> {
        check_guard(self, before_submit)?;
        self.contact_rpc_raw(request).await
    }

    async fn create_chatroom_guarded<F: FnOnce() -> Result<()>>(
        &self,
        members: &[String],
        name: Option<&str>,
        before_submit: F,
    ) -> Result<GroupMutationReply> {
        let state = self.export_account_state().map_err(tag_not_submitted)?;
        let action = GroupMutation::Create {
            members: members.to_vec(),
            name: name.map(str::to_owned),
        };
        let requests =
            group_mutation_requests(&state, &action, false).map_err(tag_not_submitted)?;
        ensure!(
            requests.len() == 1,
            tag_not_submitted(anyhow!("unexpected_create_steps"))
        );
        let rpc = &requests[0];
        check_guard(self, before_submit)?;
        let raw = self.group_mutation_raw(rpc).await?;
        decode_group_mutation(rpc, &raw, members)
    }

    async fn edit_chatroom_guarded<F: FnOnce() -> Result<()>>(
        &self,
        action: &GroupMutation,
        before_submit: F,
    ) -> Result<GroupMutationReply> {
        let state = self.export_account_state().map_err(tag_not_submitted)?;
        let requests = if let GroupMutation::SetAnnouncement { group_id, .. } = action {
            let build = || -> Result<_> {
                let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH)?;
                let source = wechat_protocol::group_announcement_source_id(
                    group_id, &state.own_username, now.as_micros().try_into()?,
                );
                let data = hex::encode(wechat_protocol::crypto::random::<16>()?);
                wechat_protocol::group_announcement_request(
                    &state, action, now.as_secs().try_into()?, &source, &data,
                )
            };
            vec![build().map_err(tag_not_submitted)?]
        } else {
            group_mutation_requests(&state, action, false).map_err(tag_not_submitted)?
        };
        ensure!(
            requests.len() == 1,
            tag_not_submitted(anyhow!("unexpected_edit_steps"))
        );
        let rpc = &requests[0];
        check_guard(self, before_submit)?;
        let raw = self.group_mutation_raw(rpc).await?;
        let requested: &[String] = match action {
            GroupMutation::AddMembers { members, .. }
            | GroupMutation::RemoveMembers { members, .. }
            | GroupMutation::Create { members, .. } => members,
            _ => &[],
        };
        decode_group_mutation(rpc, &raw, requested)
    }

    async fn leave_chatroom_guarded<F: Fn() -> Result<()>>(
        &self,
        room: &str,
        before_step: F,
    ) -> Result<GroupMutationReply> {
        let state = self.export_account_state().map_err(tag_not_submitted)?;
        let action = GroupMutation::Leave {
            group_id: room.to_owned(),
        };
        let requests =
            group_mutation_requests(&state, &action, false).map_err(tag_not_submitted)?;
        let mut last = None;
        for rpc in &requests {
            check_guard(self, &before_step)?;
            let raw = self.group_mutation_raw(rpc).await?;
            last = Some(decode_group_mutation(rpc, &raw, &[])?);
        }
        last.ok_or_else(|| anyhow!("leave_room_no_steps"))
    }

    async fn set_thread_preference_guarded<F: Fn() -> Result<()>>(
        &self,
        record: &ContactRecord,
        action: &GroupMutation,
        before_step: F,
    ) -> Result<GroupMutationReply> {
        let state = self.export_account_state().map_err(tag_not_submitted)?;
        let flags = thread_preference_flags(record).map_err(tag_not_submitted)?;
        let requests = match action {
            GroupMutation::Fold { folded, .. } => {
                if *folded && flags.muted != Some(true) {
                    return Err(anyhow!("fold_requires_mute").context(NativeRequestNotSubmitted));
                }
                wechat_protocol::contact_folding_requests(record, *folded)
                    .map_err(tag_not_submitted)?
            }
            GroupMutation::Pin { pinned, .. } => {
                contact_pinning_requests(record, *pinned).map_err(tag_not_submitted)?
            }
            GroupMutation::Mute { muted, .. } if !record.username.ends_with("@chatroom") => {
                vec![contact_notification_request(record, *muted).map_err(tag_not_submitted)?]
            }
            GroupMutation::Mute { .. } => {
                group_mutation_requests(&state, action, flags.group_folded == Some(true))
                    .map_err(tag_not_submitted)?
            }
            _ => return Err(anyhow!("invalid_preference").context(NativeRequestNotSubmitted)),
        };
        let mut last = None;
        for rpc in &requests {
            // After step one was accepted, any failure remains unconfirmed.
            // Do not submit a dependent step on an uncertain/rejected reply.
            if let Err(error) = check_guard(self, &before_step) {
                return Err(if last.is_some() {
                    anyhow!("partial_thread_preference")
                } else {
                    error
                });
            }
            let raw = self.group_mutation_raw(rpc).await.map_err(|error| {
                if last.is_some() && error.is::<NativeRequestNotSubmitted>() {
                    anyhow!("partial_thread_preference")
                } else {
                    error
                }
            })?;
            let reply = decode_group_mutation(rpc, &raw, &[])?;
            if reply.uncertain
                || !reply.accepted
                || reply.service_code != 0
                || reply.command_results.iter().any(|code| *code != 0)
            {
                if last.is_some() {
                    return Err(anyhow!("partial_thread_preference"));
                }
                return Ok(reply);
            }
            last = Some(reply);
        }
        last.ok_or_else(|| anyhow!("thread_preference_no_steps"))
    }

    async fn update_contact_privacy_guarded<F: FnOnce() -> Result<()>>(
        &self,
        username: &str,
        before: ContactPrivacySettings,
        after: ContactPrivacySettings,
        before_submit: F,
    ) -> Result<ContactPrivacyReply> {
        let state = self.export_account_state().map_err(tag_not_submitted)?;
        let rpc = contact_privacy_request(&state, username, &before, &after)
            .map_err(tag_not_submitted)?;
        check_guard(self, before_submit)?;
        let raw = self.contact_rpc_raw(&rpc).await?;
        decode_contact_privacy_reply(&rpc, &raw)
    }

    async fn send_pat_guarded<F: FnOnce() -> Result<()>>(
        &self,
        chat_username: &str,
        patted_username: &str,
        ref_create_time: u64,
        ref_local_id: u64,
        now_ms: u64,
        before_submit: F,
    ) -> Result<SendPatResponse> {
        let client_id = pat_client_id(
            chat_username,
            ref_create_time as u32,
            ref_local_id as u32,
            now_ms,
        );
        check_guard(self, before_submit)?;
        self.send_pat(chat_username, patted_username, &client_id)
            .await
    }

    async fn send_app_msg_with_source_guarded<F: FnOnce() -> Result<()>>(
        &self,
        params: &wechat_protocol::forward::AppMsgSendParams,
        msg_source: Option<&str>,
        before_submit: F,
    ) -> Result<wechat_protocol::forward::AppMsgSendReply> {
        check_guard(self, before_submit)?;
        self.send_app_msg_with_source(params, msg_source).await
    }
}

#[allow(async_fn_in_trait)]
pub trait AsyncPushConnectionGuardedExt {
    async fn heartbeat_guarded<F: FnOnce() -> Result<()>>(
        &mut self,
        cursor: &[u8],
        before_submit: F,
    ) -> Result<Heartbeat>;
    async fn sync_guarded<F: FnOnce() -> Result<()>>(
        &mut self,
        cursor: &[u8],
        scene: u32,
        before_submit: F,
    ) -> Result<SyncBatch>;
    async fn send_sticker_chunk_raw_guarded<F: FnOnce() -> Result<()>>(
        &mut self,
        chunk: &StickerSendChunk<'_>,
        before_submit: F,
    ) -> Result<Vec<u8>>;
    async fn send_sticker_chunk_with_quote_raw_guarded<F: FnOnce() -> Result<()>>(
        &mut self,
        chunk: &StickerSendChunk<'_>,
        size: StickerChunkSize,
        quote: Option<MediaQuote>,
        before_submit: F,
    ) -> Result<Vec<u8>>;
}

impl AsyncPushConnectionGuardedExt for AsyncPushConnection {
    async fn heartbeat_guarded<F: FnOnce() -> Result<()>>(
        &mut self,
        cursor: &[u8],
        before_submit: F,
    ) -> Result<Heartbeat> {
        before_submit().map_err(tag_not_submitted)?;
        self.heartbeat(cursor).await
    }

    async fn sync_guarded<F: FnOnce() -> Result<()>>(
        &mut self,
        cursor: &[u8],
        scene: u32,
        before_submit: F,
    ) -> Result<SyncBatch> {
        before_submit().map_err(tag_not_submitted)?;
        self.sync(cursor, scene).await
    }

    async fn send_sticker_chunk_raw_guarded<F: FnOnce() -> Result<()>>(
        &mut self,
        chunk: &StickerSendChunk<'_>,
        before_submit: F,
    ) -> Result<Vec<u8>> {
        before_submit().map_err(tag_not_submitted)?;
        self.send_sticker_chunk_raw(chunk).await
    }

    async fn send_sticker_chunk_with_quote_raw_guarded<F: FnOnce() -> Result<()>>(
        &mut self,
        chunk: &StickerSendChunk<'_>,
        size: StickerChunkSize,
        quote: Option<MediaQuote>,
        before_submit: F,
    ) -> Result<Vec<u8>> {
        before_submit().map_err(tag_not_submitted)?;
        self.send_sticker_chunk_with_quote_raw(chunk, size, quote)
            .await
    }
}
