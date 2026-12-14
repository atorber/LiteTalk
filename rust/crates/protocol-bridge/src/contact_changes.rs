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
        && (crate::contact_remark::valid_peer(id, own) || crate::group_management::valid_room(id))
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
}

impl Hints {
    pub fn observe(&mut self, payload: &[u8], own: &str) -> Option<String> {
        use wechat_protocol::protobuf as p;
        let record = wire::decode_contact_record(payload).ok()?;
        let peer = record.username;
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
    }))
}

pub(crate) fn observation(
    result: wire::ContactLookup,
    peer: &str,
    own: &str,
    group_joined: bool,
) -> Option<Value> {
    if !valid_target(peer, own) {
        return None;
    }
    let record = crate::directory::one_contact(result, peer)?;
    let membership = crate::contact_removal::observe(&record, own).map(|row| row.member);
    let profile = crate::directory::contact_view(&record);
    // Keep room authorization separate from ordinary-contact membership:
    // a label cannot grant room membership or make a departed room writable.
    let preferences = if membership == Some(true) || group_joined {
        crate::thread_preferences::observe(record, peer, own, group_joined).map(|row| row.view())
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
        assert!(observation(wire(record.clone()), "other", "self", false).is_none());
        assert!(observation(wire(record.clone()), "peer", "peer", false).is_none());
        let mut incomplete = record.clone();
        incomplete.raw = p::bytes(1, &p::bytes(1, b"peer"));
        let partial = observation(wire(incomplete), "peer", "self", false).unwrap();
        assert!(partial["member"].is_null());
        assert!(partial["preferences"].is_null());
        record.large_avatar_url = Some("https://ignored.invalid".to_string());
        let verified = observation(wire(record), "peer", "self", false).unwrap();
        assert_eq!(verified["member"], true);
        assert_eq!(verified["profile"]["displayName"], "Observed");
        assert!(!verified.to_string().contains("ignored.invalid"));
    }
}
