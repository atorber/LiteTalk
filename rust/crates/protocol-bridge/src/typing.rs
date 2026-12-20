//! Outbound 1:1 typing and voice-recording indicator support for iOS.
//!
//! Uses `wechat_protocol::typing` (`cmdId = 636` one-way long-link frames and
//! CGI `17849` per-contact ticket sync) with an in-memory per-account ticket
//! cache cleared on account change or close.
use serde::{Deserialize, Serialize};
use std::{
    collections::HashMap,
    time::{Duration, Instant},
};
use wechat_protocol::typing::{
    TypingStatus, TypingTicketSyncReply, TICKET_SYNC_SCENE_DEFAULT, TICKET_SYNC_SCENE_NOTIFIED,
};

pub(crate) const MAX_THREAD_ID_BYTES: usize = 256;
pub(crate) const MAX_CACHED_TICKETS: usize = 20_000;
pub(crate) const MAX_TICKET_SYNC_PAGES: usize = 16;
const TICKET_MISS_REFRESH_COOLDOWN: Duration = Duration::from_secs(15);

const TYPING_SYSTEM_PEERS: &[&str] = &[
    "filehelper",
    "weixin",
    "weibo",
    "fmessage",
    "floatbottle",
    "medianote",
    "qmessage",
    "tmessage",
    "masssendapp",
    "newsapp",
    "blogapp",
    "qqmail",
    "qqsync",
    "lbsapp",
    "shakeapp",
    "brandsessionholder",
    "brandservicesessionholder",
    "appbrandcustomerservicemsg",
    "service_officialaccounts",
    "notifymessage",
    "notification_messages",
    "wa_app_kefu_message",
    "wxzhifu",
];

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum TypingMode {
    #[default]
    Typing,
    Recording,
}

impl TypingMode {
    pub(crate) const fn wire_status(self, active: bool) -> TypingStatus {
        match (self, active) {
            (Self::Typing, true) => TypingStatus::Typing,
            (Self::Typing, false) => TypingStatus::StopTyping,
            (Self::Recording, true) => TypingStatus::Recording,
            (Self::Recording, false) => TypingStatus::StopRecording,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum TypingDeliveryStatus {
    Sent,
    UnsupportedThread,
    TicketUnavailable,
    Disconnected,
}

/// True when `thread_id` has the shape of a 1:1 personal WeChat contact that
/// can receive typing indicators (excludes groups, WeCom, official accounts,
/// built-in system threads, and self).
pub(crate) fn is_typing_supported_thread(thread_id: &str, own_username: &str) -> bool {
    !thread_id.is_empty()
        && thread_id.len() <= MAX_THREAD_ID_BYTES
        && thread_id != own_username
        && !thread_id.chars().any(char::is_control)
        && !thread_id.contains('@')
        && !thread_id.starts_with("gh_")
        && !TYPING_SYSTEM_PEERS.contains(&thread_id)
}

#[derive(Default)]
pub(crate) struct TypingTicketCache {
    account: Option<String>,
    synckey: u64,
    synced_once: bool,
    last_sync_at: Option<Instant>,
    dirty: bool,
    tickets: HashMap<String, Vec<u8>>,
}

impl TypingTicketCache {
    pub(crate) fn reset_if_account_changed(&mut self, account: &str) {
        if self.account.as_deref() != Some(account) {
            self.clear();
            self.account = Some(account.to_owned());
        }
    }

    pub(crate) fn mark_dirty(&mut self) {
        self.dirty = true;
    }

    pub(crate) fn cached_ticket(&self, thread_id: &str) -> Option<Vec<u8>> {
        self.tickets.get(thread_id).cloned()
    }

    pub(crate) fn sync_scene_needed(&self, thread_id: &str) -> Option<u32> {
        if self.dirty && self.synced_once {
            Some(TICKET_SYNC_SCENE_NOTIFIED)
        } else if self.tickets.contains_key(thread_id) {
            None
        } else if !self.synced_once
            || self
                .last_sync_at
                .is_none_or(|at| at.elapsed() >= TICKET_MISS_REFRESH_COOLDOWN)
        {
            Some(TICKET_SYNC_SCENE_DEFAULT)
        } else {
            None
        }
    }

    pub(crate) fn synckey(&self) -> u64 {
        self.synckey
    }

    pub(crate) fn apply_page(&mut self, reply: TypingTicketSyncReply) {
        if reply.reset {
            self.tickets.clear();
        }
        self.synckey = reply.synckey;
        self.synced_once = true;
        self.dirty = false;
        self.last_sync_at = Some(Instant::now());
        for item in reply.items {
            if item.ticket.is_empty() {
                self.tickets.remove(&item.username);
            } else if self.tickets.contains_key(&item.username)
                || self.tickets.len() < MAX_CACHED_TICKETS
            {
                self.tickets.insert(item.username, item.ticket);
            }
        }
    }

    pub(crate) fn clear(&mut self) {
        self.account = None;
        self.synckey = 0;
        self.synced_once = false;
        self.last_sync_at = None;
        self.dirty = false;
        self.tickets.clear();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use wechat_protocol::typing::TypingTicketItem;

    #[test]
    fn typing_thread_filter_matches_upstream_rules() {
        assert!(is_typing_supported_thread("wxid_peer123", "wxid_self"));
        assert!(is_typing_supported_thread("alice", "wxid_self"));
        assert!(!is_typing_supported_thread("", "wxid_self"));
        assert!(!is_typing_supported_thread("wxid_self", "wxid_self"));
        assert!(!is_typing_supported_thread("group@chatroom", "wxid_self"));
        assert!(!is_typing_supported_thread("corp@openim", "wxid_self"));
        assert!(!is_typing_supported_thread(
            "support@kefu.openim",
            "wxid_self"
        ));
        assert!(!is_typing_supported_thread("gh_official", "wxid_self"));
        assert!(!is_typing_supported_thread("filehelper", "wxid_self"));
        assert!(!is_typing_supported_thread("weixin", "wxid_self"));
        assert!(!is_typing_supported_thread("bad\npeer", "wxid_self"));
        assert!(!is_typing_supported_thread(
            &"a".repeat(MAX_THREAD_ID_BYTES + 1),
            "wxid_self"
        ));
    }

    #[test]
    fn ticket_cache_handles_sync_dirty_cooldown_and_reset() {
        let mut cache = TypingTicketCache::default();
        cache.reset_if_account_changed("wxid_self");
        assert_eq!(
            cache.sync_scene_needed("wxid_peer"),
            Some(TICKET_SYNC_SCENE_DEFAULT)
        );
        cache.apply_page(TypingTicketSyncReply {
            continue_flag: 0,
            synckey: 42,
            reset: false,
            items: vec![TypingTicketItem {
                username: "wxid_peer".into(),
                ticket: vec![1, 2, 3],
                sub_type: 1,
            }],
        });
        assert_eq!(cache.synckey(), 42);
        assert_eq!(cache.cached_ticket("wxid_peer"), Some(vec![1, 2, 3]));
        assert_eq!(cache.sync_scene_needed("wxid_peer"), None);
        // Unknown peer within 15s cooldown does not trigger another sync.
        assert_eq!(cache.sync_scene_needed("wxid_missing"), None);

        // ReliableNotify biz-7 marks cache dirty and forces scene=3 even for cached peers.
        cache.mark_dirty();
        assert_eq!(
            cache.sync_scene_needed("wxid_peer"),
            Some(TICKET_SYNC_SCENE_NOTIFIED)
        );

        // Empty ticket deletes entry; account change clears cache.
        cache.apply_page(TypingTicketSyncReply {
            continue_flag: 0,
            synckey: 43,
            reset: false,
            items: vec![TypingTicketItem {
                username: "wxid_peer".into(),
                ticket: vec![],
                sub_type: 1,
            }],
        });
        assert_eq!(cache.cached_ticket("wxid_peer"), None);

        cache.reset_if_account_changed("wxid_other");
        assert_eq!(cache.synckey(), 0);
        assert_eq!(
            cache.sync_scene_needed("wxid_peer"),
            Some(TICKET_SYNC_SCENE_DEFAULT)
        );
    }
}
