//! Project only known account-owned incoming controls and keep notification
//! sends scoped to a single journaled conversation boundary.
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::{HashMap, HashSet};
use wechat_ext_compat::status_notify_ext::ReadKind;
use wechat_protocol::{wire::AddMessage, SessionReadNotification};

#[derive(Clone, Eq, PartialEq, Deserialize, Serialize)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
pub(crate) struct Boundary {
    pub(crate) thread: String,
    pub(crate) server_id: String,
    pub(crate) through_time: u32,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Intent {
    pub(crate) account: String,
    pub(crate) confirmed_thread: String,
    pub(crate) operation: String,
    pub(crate) boundary: Boundary,
}

fn valid_target(thread: &str, own: &str) -> bool {
    // Enabling WeCom or official-account settings must not opt a new recipient into read notifications.
    (crate::thread_preferences::valid_target(thread, own)
        && !crate::native_session::directory_actions::enterprise(thread)
        && !thread.starts_with("gh_"))
        || (thread
            .strip_suffix("@im.chatroom")
            .is_some_and(|prefix| !prefix.is_empty() && !prefix.contains('@'))
            && wechat_protocol::ordinary_identity(thread).is_ok())
}

impl Intent {
    pub(crate) fn valid(&self, own: &str) -> bool {
        let boundary = &self.boundary;
        self.account == own
            && self.confirmed_thread == boundary.thread
            && valid_target(&boundary.thread, own)
            && crate::text_send::client_id(self.operation.as_bytes()) != 0
            && boundary.through_time != 0
            && boundary
                .server_id
                .parse::<u64>()
                .is_ok_and(|id| id != 0 && id.to_string() == boundary.server_id)
    }

    pub(crate) fn notification(&self) -> SessionReadNotification {
        SessionReadNotification {
            peer_username: self.boundary.thread.clone(),
            last_message_server_id: self.boundary.server_id.clone(),
            last_message_create_time: self.boundary.through_time,
            client_message_id: self.operation.clone(),
        }
    }

    pub(crate) fn outcome(&self, status: &str, approval: bool) -> Value {
        json!({"operation":self.operation,"boundary":self.boundary,"status":status,"approvalRequired":approval})
    }
}

#[derive(Default)]
pub(crate) struct State {
    // Swift keeps durable records across restarts; this also fences any
    // duplicate handed to the same native session.
    through: HashMap<String, (u32, HashSet<String>)>,
}

impl State {
    pub(crate) fn can_submit(&self, boundary: &Boundary) -> bool {
        self.through
            .get(&boundary.thread)
            .is_none_or(|(stamp, ids)| {
                boundary.through_time > *stamp
                    || (boundary.through_time == *stamp && !ids.contains(&boundary.server_id))
            })
    }

    pub(crate) fn record_submission(&mut self, boundary: &Boundary) {
        let (stamp, ids) = self.through.entry(boundary.thread.clone()).or_default();
        if boundary.through_time > *stamp {
            *stamp = boundary.through_time;
            ids.clear();
        }
        if boundary.through_time == *stamp {
            ids.insert(boundary.server_id.clone());
        }
    }
}

// agent-wechat e53e1a0, wechat-core/src/{contact_classification.rs,data}
// (MIT). These private tables are not exported by wechat-protocol. Compare
// the original, case-sensitive spelling; never use a normalized contact key.
const CLASSIFIED: &[u8; 2772 * 32] = include_bytes!("data/classified_accounts.bin");
const GH_EXCLUSIONS: &[u8; 442 * 32] = include_bytes!("data/gh_exclusions.bin");

fn contains(table: &[u8], peer: &str) -> bool {
    let key: [u8; 32] = Sha256::digest(peer.as_bytes()).into();
    table.as_chunks::<32>().0.binary_search(&key).is_ok()
}

#[derive(Clone, Copy, Debug, Eq, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) enum PeerKind {
    Ordinary,
    Group,
    Excluded,
    Aggregate,
    Classified,
}

fn classify(peer: &str) -> PeerKind {
    use PeerKind::*;
    if peer.ends_with("@chatroom") || peer.ends_with("@im.chatroom") {
        return Group;
    }
    match peer {
        "brandsessionholder"
        | "brandservicesessionholder"
        | "qmessage"
        | "floatbottle"
        | "medianote"
        | "masssendapp"
        | "qqsync"
        | "lbsapp"
        | "shakeapp"
        | "appbrandcustomerservicemsg"
        | "service_officialaccounts"
        | "gh_22b87fa7cb3c"
        | "gh_43f2581f6fd6" => Excluded,
        "notifymessage" | "notification_messages" => Aggregate,
        "weixin" => Ordinary,
        _ if peer.starts_with("gh_") => {
            if peer.ends_with("@app") || contains(GH_EXCLUSIONS, peer) {
                Ordinary
            } else {
                Classified
            }
        }
        _ if peer.starts_with("phacct_") || contains(CLASSIFIED, peer) => Classified,
        _ => Ordinary,
    }
}

// Same key as ArchivedDeferredCommand, scoped to the account's database.
// Hash the authenticated packet, not the normalized XML or the time alone.
pub(crate) fn receipt(payload: &[u8]) -> String {
    hex::encode(
        Sha256::new()
            .chain_update(5i32.to_be_bytes())
            .chain_update(payload)
            .finalize(),
    )
}

#[derive(Debug, Eq, PartialEq)]
pub(crate) struct Remote {
    pub thread: String,
    pub time: u32,
    pub kind: ReadKind,
    pub peer: PeerKind,
}

impl Remote {
    pub fn clears(&self) -> bool {
        match self.kind {
            ReadKind::Read => true,
            ReadKind::Entry | ReadKind::Exit => {
                !matches!(self.peer, PeerKind::Excluded | PeerKind::Aggregate)
            }
            ReadKind::MarkUnread => false,
        }
    }

    pub fn incomplete(&self) -> bool {
        self.kind == ReadKind::Exit
            || (self.kind == ReadKind::Entry
                && matches!(self.peer, PeerKind::Classified | PeerKind::Aggregate))
    }

    pub fn control(&self, payload: &[u8]) -> Value {
        let op = match self.kind {
            ReadKind::Read => 1,
            ReadKind::Entry => 2,
            ReadKind::Exit => 5,
            ReadKind::MarkUnread => 13,
        };
        json!({"receipt":receipt(payload),"op":op,"peer":self.peer,"thread":self.thread,"time":self.time})
    }
}

pub(crate) fn remote(msg: &AddMessage, own: &str) -> Option<Remote> {
    let (read, kind) = wechat_ext_compat::status_notify_ext::remote_read(msg, own)?;
    // Receive-only identity checks. The outbound allowlist above is never
    // broadened by a read marker for a service account or OpenIM peer.
    if read.thread.is_empty()
        || read.thread.len() > 512
        || read.thread.chars().any(|c| c.is_whitespace() || c.is_control())
        || read.thread.eq_ignore_ascii_case(own)
    {
        return None;
    }
    let time = u32::try_from(read.through_time).ok().filter(|t| *t > 0)?;
    Some(Remote {
        peer: classify(&read.thread),
        thread: read.thread,
        time,
        kind,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{decode_page, fixture_message_kind, pack_sync, DEMO_ACCOUNT};

    #[test]
    fn mobile_aliases_still_require_a_unique_own_account_cutoff() {
        let xml = r#"<msg><op id="2"><username>peer</username><name>lastMessage</name><arg><![CDATA[{"serverId":"123","createTime":"125"}]]></arg></op></msg>"#;
        let raw = fixture_message_kind(DEMO_ACCOUNT, "peer", xml, 99, 100, 51);
        let mut msg = wechat_protocol::wire::decode_add_message(&raw, DEMO_ACCOUNT).unwrap();
        assert_eq!(
            remote(&msg, DEMO_ACCOUNT),
            Some(Remote {
                thread: "peer".into(),
                time: 100,
                kind: ReadKind::Entry,
                peer: PeerKind::Ordinary
            })
        );
        assert!(remote(&msg, "foreign").is_none());
        msg.content = xml
            .replace("\"serverId\"", r#""messageSvrId":"999","serverId""#)
            .into_bytes();
        assert!(remote(&msg, DEMO_ACCOUNT).is_none());
    }

    #[test]
    fn recognized_read_controls_do_not_surface_as_messages_and_use_outer_cutoff() {
        let xml = |op, peer| {
            format!(
                r#"<msg><op id="{op}"><username>{peer}</username><name>lastMessage</name><arg><![CDATA[{{"messageSvrId":"18446744073709551615","MsgCreateTime":"1700000000123"}}]]></arg></op></msg>"#
            )
        };
        let fixture = |op, peer, id, time| {
            (
                5,
                fixture_message_kind(DEMO_ACCOUNT, peer, &xml(op, peer), id, time, 51),
            )
        };
        let packet = pack_sync(
            &[
                fixture(1, "peer", 10, 120),
                fixture(2, "peer", 11, 100),
                fixture(5, "team@im.chatroom", 12, 105),
                fixture(2, "qmessage", 22, 991),
                fixture(2, "team@chatroom", 23, 107),
                fixture(123, "peer", 13, 807),
                fixture(2, "notifymessage", 14, 909),
                (
                    5,
                    fixture_message_kind("peer", DEMO_ACCOUNT, &xml(1, "peer"), 15, 980, 51),
                ),
            ],
            1,
            0,
        )
        .unwrap();
        let projected: Value =
            serde_json::from_slice(&decode_page(&packet, &[], DEMO_ACCOUNT).unwrap()).unwrap();
        assert_eq!(
            projected["readCutoffs"],
            json!({"peer":120,"team@im.chatroom":105,"team@chatroom":107})
        );
        assert_eq!(projected["messages"], json!([]));
        let deferred = projected["deferred"].as_array().unwrap();
        assert_eq!(deferred.len(), 4); // Exit, unknown, aggregate and foreign sender.
        assert_eq!(
            deferred[0]["payload"],
            json!(fixture(5, "team@im.chatroom", 12, 105).1)
        );
        assert_eq!(
            deferred[1]["payload"],
            json!(fixture(123, "peer", 13, 807).1)
        );
    }

    #[test]
    fn upstream_classification_does_not_grant_send_permission() {
        for table in [CLASSIFIED.as_slice(), GH_EXCLUSIONS.as_slice()] {
            assert!(table.as_chunks::<32>().0.windows(2).all(|w| w[0] < w[1]));
        }
        for id in [
            "mphelper",
            "readerapp",
            "qqsafe",
            "gh_synthetic0000",
            "phacct_test",
        ] {
            assert_eq!(classify(id), PeerKind::Classified);
        }
        for id in ["MPHELPER", "weixin", "gh_synthetic0000@app"] {
            assert_eq!(classify(id), PeerKind::Ordinary);
        }
        assert_eq!(classify("gh_22b87fa7cb3c"), PeerKind::Excluded);
        assert_eq!(classify("notification_messages"), PeerKind::Aggregate);
        assert!(!valid_target("gh_synthetic0000", "self"));
        assert!(!valid_target("peer@openim", "self"));
    }

    #[test]
    fn read_notification_state_fences_duplicate_or_older_boundaries() {
        assert!(!valid_target("colleague@openim", "self"));
        assert!(valid_target("team@im.chatroom", "self"));
        let mut states = State::default();
        let boundary = |thread: &str, through_time, server_id: &str| Boundary {
            thread: thread.to_owned(),
            through_time,
            server_id: server_id.to_owned(),
        };
        let original = boundary("peer", 500, "98");
        assert!(states.can_submit(&original));
        states.record_submission(&original);
        assert!(!states.can_submit(&original));
        assert!(!states.can_submit(&boundary("peer", 499, "18446744073709551615")));
        let same_second = boundary("peer", 500, "7");
        assert!(states.can_submit(&same_second));
        states.record_submission(&same_second);
        assert!(!states.can_submit(&original));
        assert!(!states.can_submit(&same_second));
        for index in 0..8_005 {
            let item = boundary(&format!("contact_{index}"), 500, "1");
            assert!(states.can_submit(&item));
            states.record_submission(&item);
        }
        assert!(states.can_submit(&boundary("peer", 501, "7")));
        assert!(states.can_submit(&boundary("other", 499, "7")));
    }
}
