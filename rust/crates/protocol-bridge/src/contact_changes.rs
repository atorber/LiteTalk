//! Independent ContactSync. Sparse ModContact records are clues for an exact
//! lookup, not permission grants or complete display records.
use base64::{engine::general_purpose::STANDARD, Engine};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use wechat_protocol::{
    contact_sync::{self, ContactSyncBatch},
    wire,
};

pub(crate) const MAX_CONTACT_CURSOR: usize = 65_536;
// Match the decoder's wire bounds. The archive batches are bounded separately;
// a single untrusted opaque command still has to fit one batch on its own.
const MAX_PAGE_COMMANDS: usize = 10_000;
const MAX_PAGE_BYTES: usize = 16 * 1024 * 1024;
const MAX_DEFERRED_BYTES: usize = 256 * 1024;

pub(crate) fn batch_digest(value: &impl serde::Serialize) -> Option<String> {
    // Do not allocate another decimal-encoded copy of a potentially large page.
    let mut hash = Sha256::new();
    serde_json::to_writer(&mut hash, value).ok()?;
    Some(hex::encode(hash.finalize()))
}

pub(crate) fn valid_target(id: &str, own: &str) -> bool {
    !id.eq_ignore_ascii_case(own)
        && (crate::contact_remark::valid_peer(id, own)
            || crate::contact_remark::valid_business_peer(id, own)
            || crate::group_management::valid_room(id))
}

pub(crate) fn cursor(encoded: &str) -> Option<Vec<u8>> {
    if encoded.len() > MAX_CONTACT_CURSOR.div_ceil(3) * 4 {
        return None;
    }
    let raw = STANDARD.decode(encoded).ok()?;
    contact_sync::validate_cursor(&raw).ok()?;
    Some(raw)
}

/// NewSync and ContactSync use the same sparse ModContact decoder.
/// Coalesce version hints only; lookup/removal events stay in wire order.
#[derive(Default)]
pub(crate) struct Hints {
    pub directory_events: Vec<Value>,
    pub peers: std::collections::BTreeSet<String>,
    pub rosters: std::collections::BTreeMap<String, u32>,
    pub announcements: std::collections::BTreeMap<String, u32>,
    pub pin_updates: std::collections::BTreeMap<String, bool>,
    pub mute_updates: std::collections::BTreeMap<String, bool>,
    pub group_saved_updates: std::collections::BTreeMap<String, bool>,
}

impl Hints {
    pub fn clear_peer_flags(&mut self, peer: &str) {
        self.pin_updates.remove(peer);
        self.mute_updates.remove(peer);
        self.group_saved_updates.remove(peer);
    }

    pub fn observe(&mut self, payload: &[u8], own: &str) -> Option<String> {
        use wechat_protocol::protobuf as p;
        let record = wire::decode_contact_record(payload).ok()?;
        let peer = record.username.clone();
        if !valid_target(&peer, own) {
            return None;
        }
        if crate::group_management::valid_room(&peer) {
            let fields = p::decode(&record.raw).ok()?;
            for (field, versions) in [(53, &mut self.rosters), (64, &mut self.announcements)] {
                if let Ok(Some(p::Value::Varint(raw))) = p::optional(&fields, field) {
                    if let Ok(version) = u32::try_from(*raw) {
                        if version != 0 {
                            let wanted = versions.entry(peer.clone()).or_default();
                            *wanted = (*wanted).max(version);
                        }
                    }
                }
            }
            if let Some(saved) = wechat_ext_compat::group_ext::is_group_saved_to_contacts(&record)
            {
                self.group_saved_updates.insert(peer.clone(), saved);
            }
        }
        if let Ok(flags) = wechat_ext_compat::contact_ops::thread_preference_flags(&record) {
            if let Some(pinned) = flags.pinned {
                self.pin_updates.insert(peer.clone(), pinned);
            }
            if let Some(muted) = flags.muted {
                self.mute_updates.insert(peer.clone(), muted);
            }
        }
        self.peers.insert(peer.clone());
        Some(peer)
    }
}

pub(crate) fn page(batch: ContactSyncBatch, prior: &[u8], own: &str) -> Option<Value> {
    contact_sync::validate_cursor(&batch.cursor).ok()?;
    let more = batch.continuation.iter().any(|value| *value != 0);
    if batch.commands.len() > MAX_PAGE_COMMANDS
        || batch.raw.len() > MAX_PAGE_BYTES
        || (more && batch.cursor == prior)
    {
        return None;
    }
    // Same identity as upstream's contact batch. Never expose the unprojected bytes.
    let batch_digest = batch_digest(&batch)?;
    let mut events = Vec::new();
    let mut positions = Vec::new();
    let mut hints = Hints::default();
    let mut deferred = Vec::new();
    let mut bytes = 0usize;
    for (position, command) in batch.commands.into_iter().enumerate() {
        let payload = command.payload.as_slice();
        let family = crate::sync_kind(command.id);
        if family == crate::SyncKind::Contact && !payload.is_empty() && payload.len() <= 256 * 1024
        {
            if let Some(peer) = hints.observe(payload, own) {
                positions.push(position);
                events.push(json!({"kind":"lookup", "peer":peer}));
                continue;
            }
        } else if family == crate::SyncKind::Removal {
            if let Some(peer) = crate::contact_removal::event(payload, own) {
                if valid_target(&peer, own) {
                    hints.clear_peer_flags(&peer);
                    let kind = if crate::group_management::valid_room(&peer) {
                        "depart"
                    } else {
                        "remove"
                    };
                    positions.push(position);
                    events.push(json!({"kind":kind, "peer":peer}));
                    continue;
                }
            }
        }
        // Preserve every command. Swift journals and applies these in chunks,
        // independently of the service page and before publishing the cursor.
        bytes = bytes.checked_add(payload.len())?;
        if payload.len() > MAX_DEFERRED_BYTES || bytes > MAX_PAGE_BYTES {
            return None;
        }
        deferred.push(json!({"kind":command.id, "payload":STANDARD.encode(payload)}));
    }
    Some(json!({
        "cursor":STANDARD.encode(batch.cursor), "more":more,
        "batchDigest":batch_digest, "eventPositions":positions,
        "events":events, "deferred":deferred,
        "rosterVersions":hints.rosters, "announcementVersions":hints.announcements,
        "pinUpdates":hints.pin_updates, "muteUpdates":hints.mute_updates,
        "groupSavedUpdates":hints.group_saved_updates,
    }))
}

pub(crate) fn observation(
    result: wire::ContactLookup,
    peer: &str,
    own: &str,
    group_membership: Option<bool>,
) -> Option<Value> {
    if !valid_target(peer, own) {
        return None;
    }
    let record = crate::directory::one_contact(result, peer)?;
    let is_room = crate::group_management::valid_room(peer);
    let membership = if is_room {
        let (delete_flag, in_room) = wechat_protocol::protobuf::decode(&record.raw)
            .ok()
            .map(|fields| {
                let delete_flag = wechat_protocol::protobuf::scalar(&fields, 58)
                    .ok()
                    .unwrap_or(0);
                let in_room = wechat_protocol::protobuf::scalar(&fields, 85).ok();
                (delete_flag, in_room)
            })
            .unwrap_or((0, None));
        if delete_flag != 0 || in_room == Some(2) || group_membership == Some(false) {
            Some(false)
        } else if delete_flag == 0 && (in_room == Some(1) || group_membership == Some(true)) {
            Some(true)
        } else {
            None
        }
    } else {
        crate::contact_removal::observe_membership(&record, own)
    };
    let profile = crate::directory::contact_view(&record);
    // Keep room authorization separate from ordinary-contact membership:
    // a label cannot grant room membership or make a departed room writable.
    let room_joined =
        membership == Some(true) || (is_room && group_membership == Some(true) && membership != Some(false));
    let preferences = if membership == Some(true) || (is_room && room_joined) {
        crate::thread_preferences::observe(record, peer, own, room_joined).map(|row| row.view())
    } else {
        None
    };
    Some(json!({"profile":profile,"member":membership,"preferences":preferences}))
}

#[cfg(test)]
mod tests {
    use super::*;
    use wechat_protocol::protobuf as p;

    fn fixture_cursor(value: u64) -> Vec<u8> {
        p::bytes(
            1,
            &p::message(&[p::uint(1, 11), p::uint(2, value)]).unwrap(),
        )
    }

    #[test]
    fn contact_changes_preserve_order_and_do_not_replay_sparse_fields_or_message_bytes() {
        let prior = fixture_cursor(1);
        let next = fixture_cursor(2);
        let command = |id, payload| wire::SyncCommand { id, payload };
        let lookup = p::message(&[
            p::bytes(1, &p::bytes(1, b"peer")),
            p::bytes(10, &p::bytes(1, b"unverified remark")),
        ])
        .unwrap();
        let removal = p::bytes(1, &p::bytes(1, b"peer"));
        let commands = vec![
            command(2, lookup.clone()),
            command(4, removal),
            command(4, p::bytes(1, &p::bytes(1, b"known@chatroom"))),
            command(17, lookup),
            command(2, p::bytes(1, &p::bytes(1, b"self"))),
            command(5, b"not a chat page".to_vec()),
        ];
        let batch = |key, commands| ContactSyncBatch {
            cursor: key,
            continuation: vec![0, 1],
            commands,
            raw: vec![],
        };
        let mut original = batch(next.clone(), commands);
        original.commands.insert(1, command(23, b"opaque".to_vec()));
        let result = page(original.clone(), &prior, "self").unwrap();
        assert_eq!(result["eventPositions"], json!([0, 2, 3, 4]));
        assert_eq!(
            result["batchDigest"],
            page(original.clone(), &prior, "self").unwrap()["batchDigest"]
        );
        original.commands[1].payload.push(1);
        assert_ne!(
            result["batchDigest"],
            page(original, &prior, "self").unwrap()["batchDigest"]
        );
        assert_eq!(
            result["events"],
            json!([
                {"kind":"lookup","peer":"peer"},{"kind":"remove","peer":"peer"},{"kind":"depart","peer":"known@chatroom"},{"kind":"lookup","peer":"peer"}
            ])
        );
        assert!(!result.to_string().contains("unverified remark"));
        assert_eq!(cursor(result["cursor"].as_str().unwrap()).unwrap(), next);
        assert_eq!(
            result["deferred"][2],
            json!({"kind":5,"payload":STANDARD.encode(b"not a chat page")})
        );
        assert!(page(batch(prior.clone(), vec![]), &prior, "self").is_none());
        assert!(page(
            batch(
                fixture_cursor(3),
                vec![command(999, vec![1; MAX_DEFERRED_BYTES + 1])]
            ),
            &prior,
            "self"
        )
        .is_none());
        assert!(cursor(&STANDARD.encode([0xff])).is_none());
    }

    #[test]
    fn large_opaque_page_retains_order_and_digest_across_archive_chunks() {
        let batch = ContactSyncBatch {
            cursor: fixture_cursor(7),
            continuation: vec![],
            commands: (0..1025)
                .map(|i| wire::SyncCommand {
                    id: i + 100,
                    payload: vec![i as u8; 1024],
                })
                .collect(),
            raw: vec![],
        };
        let expected = hex::encode(Sha256::digest(serde_json::to_vec(&batch).unwrap()));
        let result = page(batch, &fixture_cursor(6), "self").unwrap();
        assert_eq!(result["batchDigest"], expected);
        let held = result["deferred"].as_array().unwrap();
        assert_eq!(held.len(), 1025);
        assert_eq!(held[256]["kind"], 356);
        assert_eq!(held[1024]["kind"], 1124);
        assert_eq!(held[257]["payload"], STANDARD.encode([1u8; 1024]));
    }

    #[test]
    fn contact_changes_retain_group_versions_from_the_independent_stream() {
        let raw = p::message(&[
            p::bytes(1, &p::bytes(1, b"room@chatroom")),
            p::uint(53, 11),
            p::uint(64, 12),
        ])
        .unwrap();
        let page = page(
            ContactSyncBatch {
                cursor: fixture_cursor(3),
                continuation: vec![],
                raw: vec![],
                commands: vec![wire::SyncCommand {
                    id: 2,
                    payload: raw,
                }],
            },
            &[],
            "self",
        )
        .unwrap();
        assert_eq!(
            page["events"],
            json!([{"kind":"lookup","peer":"room@chatroom"}])
        );
        assert_eq!(page["rosterVersions"], json!({"room@chatroom":11}));
        assert_eq!(page["announcementVersions"], json!({"room@chatroom":12}));
    }

    #[test]
    fn contact_changes_use_only_exact_authenticated_membership() {
        let wire = |record| wire::ContactLookup {
            contacts: vec![record],
            results: vec![0],
        };
        let mut record = crate::contact_remark::fixture_record("peer", "Observed", 3, b"");
        assert!(observation(wire(record.clone()), "other", "self", None).is_none());
        assert!(observation(wire(record.clone()), "peer", "peer", None).is_none());
        let mut incomplete = record.clone();
        incomplete.raw = p::bytes(1, &p::bytes(1, b"peer"));
        let partial = observation(wire(incomplete), "peer", "self", None).unwrap();
        assert!(partial["member"].is_null());
        assert!(partial["preferences"].is_null());
        record.large_avatar_url = Some("https://ignored.invalid".to_string());
        let verified = observation(wire(record), "peer", "self", None).unwrap();
        assert_eq!(verified["member"], true);
        assert_eq!(verified["profile"]["displayName"], "Observed");
        assert!(!verified.to_string().contains("ignored.invalid"));

        // Ordinary peer with partial bitMask = 0x801, bitVal = 0x800 (not MMContact) -> member == false
        let partial_removed = crate::contact_remark::fixture_record("peer", "Removed", 0x800, b"");
        let partial_removed_obs = observation(wire(partial_removed), "peer", "self", None).unwrap();
        assert_eq!(partial_removed_obs["member"], false);

        // Ordinary peer with partial bitMask = 0x1, bitVal = 0 -> member == false
        let bit1_only = wire::ContactRecord {
            raw: [
                p::bytes(1, &p::bytes(1, b"peer")),
                p::bytes(2, &p::bytes(1, b"Removed")),
                p::uint(7, 1),
                p::uint(8, 0),
            ]
            .concat(),
            ..crate::contact_remark::fixture_record("peer", "Removed", 0, b"")
        };
        let bit1_obs = observation(wire(bit1_only), "peer", "self", None).unwrap();
        assert_eq!(bit1_obs["member"], false);

        // Ordinary peer with deleteFlag tag 58 = 1 -> member == false
        let mut del_flag_rec = crate::contact_remark::fixture_record("peer", "Deleted", 3, b"");
        del_flag_rec.raw.extend(p::uint(58, 1));
        let del_flag_obs = observation(wire(del_flag_rec), "peer", "self", None).unwrap();
        assert_eq!(del_flag_obs["member"], false);

        // Business (gh_*) unfollow & pin sync + @chatroom QuitChatRoom (CmdId 16) / isInChatRoom==2 / deleteFlag==1 / group_membership
        let biz_rec = crate::contact_remark::fixture_record("gh_service123", "服务号A", 0x800, b"");
        let biz_obs = observation(wire(biz_rec), "gh_service123", "self", None).unwrap();
        assert_eq!(biz_obs["member"], false);
        let biz_bit1 = wire::ContactRecord {
            raw: [
                p::bytes(1, &p::bytes(1, b"gh_service123")),
                p::bytes(2, &p::bytes(1, "服务号A".as_bytes())),
                p::uint(7, 1),
                p::uint(8, 0),
            ]
            .concat(),
            ..crate::contact_remark::fixture_record("gh_service123", "服务号A", 0, b"")
        };
        let biz_bit1_obs = observation(wire(biz_bit1), "gh_service123", "self", None).unwrap();
        assert_eq!(biz_bit1_obs["member"], false);
        let biz_pinned = crate::contact_remark::fixture_record("gh_service123", "服务号A", 0x801, b"");
        let biz_obs_pinned = observation(wire(biz_pinned), "gh_service123", "self", None).unwrap();
        assert_eq!(biz_obs_pinned["member"], true);
        assert_eq!(biz_obs_pinned["preferences"]["pinned"], true);

        // @chatroom with isInChatRoom == 2 -> member == false, preferences == null
        let mut room_rec = crate::contact_remark::fixture_record("12345@chatroom", "群聊", 0x800, b"");
        room_rec.raw.extend(p::uint(85, 2));
        let room_departed = observation(wire(room_rec), "12345@chatroom", "self", Some(true)).unwrap();
        assert_eq!(room_departed["member"], false);
        assert!(room_departed["preferences"].is_null());

        // @chatroom with deleteFlag == 1 -> member == false, preferences == null
        let mut room_del_flag = crate::contact_remark::fixture_record("12345@chatroom", "群聊", 0x800, b"");
        room_del_flag.raw.extend(p::uint(58, 1));
        let room_del_obs = observation(wire(room_del_flag), "12345@chatroom", "self", Some(true)).unwrap();
        assert_eq!(room_del_obs["member"], false);
        assert!(room_del_obs["preferences"].is_null());

        // @chatroom with group_membership == Some(false) -> member == false, preferences == null
        let room_absent = crate::contact_remark::fixture_record("12345@chatroom", "群聊", 0x800, b"");
        let room_absent_obs = observation(wire(room_absent), "12345@chatroom", "self", Some(false)).unwrap();
        assert_eq!(room_absent_obs["member"], false);
        assert!(room_absent_obs["preferences"].is_null());

        // @chatroom with group_membership == Some(true) -> member == true
        let room_active = crate::contact_remark::fixture_record("12345@chatroom", "群聊", 0x800, b"");
        let room_active_obs = observation(wire(room_active), "12345@chatroom", "self", Some(true)).unwrap();
        assert_eq!(room_active_obs["member"], true);
        assert_eq!(room_active_obs["preferences"]["pinned"], true);

        let quit_page = page(
            ContactSyncBatch {
                cursor: fixture_cursor(4),
                continuation: vec![],
                raw: vec![],
                commands: vec![
                    wire::SyncCommand { id: 16, payload: p::bytes(1, &p::bytes(1, b"12345@chatroom")) },
                    wire::SyncCommand { id: 7, payload: p::bytes(1, &p::bytes(1, b"gh_service123")) },
                ],
            },
            &[],
            "self",
        )
        .unwrap();
        assert_eq!(
            quit_page["events"],
            json!([
                {"kind":"depart","peer":"12345@chatroom"},
                {"kind":"remove","peer":"gh_service123"}
            ])
        );
    }

    #[test]
    fn contact_changes_project_pin_and_mute_updates_from_mod_contact() {
        let mod_contact = |user: &str, mask: u32, val: u32| {
            [
                p::bytes(1, &p::bytes(1, user.as_bytes())),
                p::uint(7, u64::from(mask)),
                p::uint(8, u64::from(val)),
            ]
            .concat()
        };
        let batch_page = page(
            ContactSyncBatch {
                cursor: fixture_cursor(9),
                continuation: vec![],
                raw: vec![],
                commands: vec![
                    wire::SyncCommand {
                        id: 2,
                        payload: mod_contact("friend_pin", 0x801, 0x801),
                    },
                    wire::SyncCommand {
                        id: 2,
                        payload: mod_contact("friend_unpin", 0xa01, 0x201),
                    },
                    wire::SyncCommand {
                        id: 17,
                        payload: mod_contact("12345@chatroom", 0x801, 0x801),
                    },
                    wire::SyncCommand {
                        id: 2,
                        payload: mod_contact("gh_service1", 0x801, 0x801),
                    },
                    wire::SyncCommand {
                        id: 2,
                        payload: mod_contact("friend_removed", 0x801, 0x801),
                    },
                    wire::SyncCommand {
                        id: 4,
                        payload: p::bytes(1, &p::bytes(1, b"friend_removed")),
                    },
                    wire::SyncCommand {
                        id: 2,
                        payload: mod_contact("friend_uncovered", 0x1, 0x801),
                    },
                ],
            },
            &fixture_cursor(8),
            "self",
        )
        .unwrap();

        assert_eq!(
            batch_page["pinUpdates"],
            json!({
                "friend_pin": true,
                "friend_unpin": false,
                "12345@chatroom": true,
                "gh_service1": true,
            })
        );
        assert_eq!(batch_page["muteUpdates"], json!({"friend_unpin": true}));
        assert_eq!(
            batch_page["groupSavedUpdates"],
            json!({"12345@chatroom": true})
        );

        let unsaved_page = page(
            ContactSyncBatch {
                cursor: fixture_cursor(10),
                continuation: vec![],
                raw: vec![],
                commands: vec![wire::SyncCommand {
                    id: 2,
                    payload: mod_contact("12345@chatroom", u32::MAX, 0),
                }],
            },
            &fixture_cursor(9),
            "self",
        )
        .unwrap();
        assert_eq!(
            unsaved_page["groupSavedUpdates"],
            json!({"12345@chatroom": false})
        );
    }
}
