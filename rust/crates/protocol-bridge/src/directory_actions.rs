//! Only public upstream request builders and decoders. A write needs a
//! reviewed, session-bound read, a matching fresh lookup and a single handoff.
//! Raw contacts, version material and account credentials stay on this side.
use super::*;
use anyhow::{ensure, Result as AnyResult};
use serde::Deserialize;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::time::{Duration, Instant};
use wechat_protocol::{
    contact_labels::{self as labels, ContactLabel, ContactLabelAssignment},
    openim::{self, OpenImOplog},
    AccountLease, ContactMark, ContactRpc,
};

#[derive(Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case", deny_unknown_fields)]
enum Change {
    Create { name: String },
    Rename { id: u32, name: String },
    Delete { id: u32 },
    Assign { ids: Vec<u32> },
    Star { enabled: bool },
    Block { enabled: bool },
    WecomRemark { name: String },
    WecomRemove,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Intent {
    account: String,
    peer: String,
    operation: String,
    expected_version: String,
    change: Change,
}

pub(crate) fn enterprise(peer: &str) -> bool {
    peer.strip_suffix("@openim")
        .is_some_and(|name| !name.is_empty() && !name.contains('@'))
        && peer.len() <= 256
        && !peer.chars().any(|c| c.is_whitespace() || c.is_control())
}

fn valid_target(peer: &str, own: &str) -> bool {
    !own.is_empty()
        && !peer.eq_ignore_ascii_case(own)
        && (peer.is_empty() || enterprise(peer) || crate::contact_remark::valid_peer(peer, own))
}

/// Upstream distinguishes an omitted field 61 from an explicit empty list.
/// Only a complete, unmasked membership can authorize replacing the whole set.
fn editable_assignment(row: &wire::ContactRecord, catalog: &[ContactLabel]) -> Option<Vec<u32>> {
    if wechat_protocol::controlled_contact_fields(&row.raw)
        .ok()?
        .contains(&61)
    {
        return None;
    }
    let raw = labels::contact_label_list(row).ok()??;
    let mut ids = labels::parse_label_ids(&raw).ok()?;
    if ids.len() > 256
        || !ids
            .iter()
            .all(|id| *id != u32::MAX && catalog.iter().any(|label| label.id == *id))
    {
        return None;
    }
    ids.sort_unstable();
    Some(ids)
}

struct Fresh {
    version: String,
    peer: String,
    labels: Vec<ContactLabel>,
    record: Option<wire::ContactRecord>,
    profile: Option<Value>,
    assigned: Option<Vec<u32>>,
}

impl Fresh {
    fn view(&self) -> Value {
        json!({"peer":self.peer, "version":self.version, "labels":self.labels,
            "profile":self.profile, "assigned":self.assigned})
    }

    fn matches(&self, change: &Change) -> bool {
        let profile = self.profile.as_ref();
        match change {
            Change::Create { name } => {
                self.peer.is_empty() && self.labels.iter().any(|v| v.name == *name)
            }
            Change::Rename { id, name } => {
                self.peer.is_empty() && self.labels.iter().any(|v| v.id == *id && v.name == *name)
            }
            Change::Delete { id } => {
                self.peer.is_empty() && !self.labels.iter().any(|v| v.id == *id)
            }
            Change::Assign { ids } => {
                self.record.is_some()
                    && self.assigned.as_ref().is_some_and(|known| {
                        known.len() == ids.len() && known.iter().all(|id| ids.contains(id))
                    })
            }
            Change::Star { enabled } => profile.is_some_and(|v| v["starred"] == *enabled),
            Change::Block { enabled } => profile.is_some_and(|v| v["blocked"] == *enabled),
            Change::WecomRemark { name } => {
                enterprise(&self.peer)
                    && profile.is_some_and(|v| v["remark"].as_str().unwrap_or_default() == name)
            }
            // A lookup failure isn't deletion evidence; require the actual 402.
            Change::WecomRemove => false,
        }
    }

    fn request(&self, state: &AccountState, change: &Change) -> AnyResult<ContactRpc> {
        let known = |id| self.labels.iter().any(|row| row.id == id);
        let free_name = |name: &str| -> AnyResult<()> {
            labels::validate_label_name(name)?;
            ensure!(
                name.trim() == name && !self.labels.iter().any(|row| row.name == name),
                "invalid_label_name"
            );
            Ok(())
        };
        let username = self.peer.clone();
        match change {
            Change::Create { name } if self.peer.is_empty() && self.labels.len() < 4096 => {
                free_name(name)?;
                labels::add_labels_request(state, &[name])
            }
            Change::Rename { id, name } if self.peer.is_empty() && known(*id) => {
                free_name(name)?;
                labels::rename_label_request(
                    state,
                    &ContactLabel {
                        id: *id,
                        name: name.clone(),
                    },
                )
            }
            Change::Delete { id } if self.peer.is_empty() && known(*id) => {
                labels::delete_labels_request(state, &[*id])
            }
            Change::Assign { ids } if self.record.is_some() && self.assigned.is_some() => {
                ensure!(
                    ids.len() <= 256
                        && ids.iter().copied().all(known)
                        && ids.iter().collect::<HashSet<_>>().len() == ids.len(),
                    "invalid_assignment"
                );
                labels::modify_contact_labels_request(
                    state,
                    &[ContactLabelAssignment {
                        username,
                        label_ids: ids.clone(),
                    }],
                )
            }
            Change::Star { enabled } | Change::Block { enabled } => {
                let star = matches!(change, Change::Star { .. });
                if let Some(record) = &self.record {
                    let mark = if star {
                        ContactMark::Star
                    } else {
                        ContactMark::Block
                    };
                    return wechat_protocol::contact_mark_request(record, mark, *enabled)?
                        .ok_or_else(|| anyhow::anyhow!("already_applied"));
                }
                ensure!(enterprise(&username), "unsupported_contact");
                let op = if star {
                    OpenImOplog::SetStar {
                        username,
                        on: *enabled,
                    }
                } else {
                    OpenImOplog::SetBlackList {
                        username,
                        on: *enabled,
                    }
                };
                openim::oplog_request(&op)
            }
            Change::WecomRemark { name } if enterprise(&username) && name.trim() == name => {
                openim::oplog_request(&OpenImOplog::SetRemark {
                    username,
                    remark: name.clone(),
                })
            }
            Change::WecomRemove if enterprise(&username) => {
                openim::oplog_request(&OpenImOplog::DelContact { username })
            }
            _ => anyhow::bail!("unsupported_directory_change"),
        }
    }
}

fn receipt(rpc: &ContactRpc, raw: &[u8], change: &Change) -> AnyResult<bool> {
    if rpc.cgi == 681 {
        let shape = wechat_protocol::GroupRpc {
            cgi: rpc.cgi,
            path: rpc.path.clone(),
            body: Vec::new(),
            opcode: Some(2),
        };
        let reply = wechat_protocol::decode_group_mutation(&shape, raw, &[])?;
        ensure!(!reply.uncertain, "unconfirmed_contact_mark");
        return Ok(reply.accepted);
    }
    use wechat_protocol::protobuf as p;
    if p::base_code(&p::decode(raw)?)? != 0 {
        return Ok(false);
    }
    if let Change::Create { name } = change {
        let added = labels::decode_added_labels(raw)?;
        ensure!(
            added.len() == 1 && added[0].name == *name && added[0].id != 0,
            "ambiguous_label_ack"
        );
    } else if rpc.cgi == openim::OPLOG_CGI.0 {
        wechat_protocol::decode_contact_request(raw)?;
    } else {
        labels::decode_label_ack(raw)?;
    }
    Ok(true)
}

impl NativeSession {
    async fn fresh_directory(
        &self,
        peer: &str,
        lease: &AccountLease,
        allowed: &Arc<AtomicBool>,
        scope: &Arc<AtomicBool>,
    ) -> Result<Fresh, SessionError> {
        self.ensure_identity()?;
        let own = &self.expected_account;
        let current =
            || lease.current() && allowed.load(Ordering::Acquire) && scope.load(Ordering::Acquire);
        ensure_directory(valid_target(peer, own) && current())?;
        let mut version = Sha256::new();
        version.update(
            serde_json::to_vec(&("ios-directory-v1", own, peer))
                .map_err(|_| SessionError::InvalidPage)?,
        );
        let mut list = Vec::new();
        let mut profile = None;
        let mut assigned = None;
        let mut record = None;
        if enterprise(peer) {
            let raw = self
                .client
                .lookup_openim_contact_raw(peer, None, None)
                .await
                .map_err(classify)?;
            ensure_directory(current())?;
            let detail = wechat_ext_compat::openim_ext::decode_openim_contact_detail(&raw, peer)
                .map_err(classify)?;
            let flag = detail.contact_type.ok_or(SessionError::InvalidPage)?;
            ensure_directory(detail.username == peer && flag & 1 != 0)?;
            version.update(flag.to_be_bytes());
            version.update(detail.remark.as_deref().unwrap_or_default().as_bytes());
            profile = Some(directory::openim_detail_view(&detail, None));
        } else {
            let mut rows =
                wechat_ext_compat::contact_labels::fetch_contact_labels_guarded(&self.rpc, || {
                    anyhow::ensure!(current(), "Directory scope ended");
                    Ok(())
                })
                .await
                .map_err(classify)?;
            ensure_directory(current() && rows.len() <= 4096)?;
            rows.sort_by_key(|row| row.id);
            ensure_directory(!rows.windows(2).any(|w| w[0].id == w[1].id))?;
            version.update(serde_json::to_vec(&rows).map_err(|_| SessionError::InvalidPage)?);
            if !peer.is_empty() {
                let reply = self
                    .client
                    .lookup_contacts_guarded(&[peer.to_owned()], || {
                        anyhow::ensure!(current(), "Directory scope ended");
                        Ok(())
                    })
                    .await
                    .map_err(classify)?;
                ensure_directory(current())?;
                let row = directory::one_contact(reply, peer).ok_or(SessionError::InvalidPage)?;
                let flags = crate::contact_remark::eligible_flags(&row, own)
                    .ok_or(SessionError::InvalidPage)?;
                version.update(flags.to_be_bytes());
                version.update(row.remark.as_deref().unwrap_or_default().as_bytes());
                assigned = editable_assignment(&row, &rows);
                version
                    .update(serde_json::to_vec(&assigned).map_err(|_| SessionError::InvalidPage)?);
                profile = Some(directory::contact_view(&row));
                record = Some(row);
            }
            list = rows;
        }
        self.ensure_identity()?;
        ensure_directory(current())?;
        Ok(Fresh {
            version: format!("{:x}", version.finalize()),
            peer: peer.into(),
            labels: list,
            record,
            profile,
            assigned,
        })
    }

    async fn bounded_directory(
        &self,
        peer: &str,
        lease: &AccountLease,
        allowed: &Arc<AtomicBool>,
        scope: &Arc<AtomicBool>,
    ) -> Result<Fresh, SessionError> {
        tokio::time::timeout(
            Duration::from_secs(30),
            self.fresh_directory(peer, lease, allowed, scope),
        )
        .await
        .map_err(|_| SessionError::TransportUnavailable)?
    }

    pub(crate) async fn open_directory_tools(
        &mut self,
        account: &str,
        peer: &str,
        allowed: Arc<AtomicBool>,
        scope: Arc<AtomicBool>,
    ) -> Result<Value, SessionError> {
        self.directory_guard.forget();
        if account != self.expected_account {
            return Err(SessionError::AccountMismatch);
        }
        let lease = self.client.account_lease().map_err(classify)?;
        let read = self
            .bounded_directory(peer, &lease, &allowed, &scope)
            .await?;
        self.directory_guard
            .observe(peer, &read.version, &(), lease, Instant::now());
        Ok(json!({"kind":"directory_tools","account":account,"directoryTools":read.view()}))
    }

    pub(crate) async fn edit_directory(
        &mut self,
        intent: Intent,
        allowed: Arc<AtomicBool>,
        scope: Arc<AtomicBool>,
    ) -> Value {
        let peer = &intent.peer;
        let outcome = |status: &str, read: Option<&Fresh>| {
            json!({
                "kind":"directory_outcome", "account": self.expected_account,
                "directoryOutcome":{"status":status,"operation":intent.operation,
                    "observed":read.map(Fresh::view)}
            })
        };
        if self.ensure_identity().is_err()
            || intent.account != self.expected_account
            || !valid_target(peer, &intent.account)
            || self.contact_removals.is_held(peer)
            || self.contact_remarks.is_held(peer)
            || self.contact_privacy.is_held(peer)
            || !allowed.load(Ordering::Acquire)
            || !scope.load(Ordering::Acquire)
        {
            return outcome("not_submitted", None);
        }
        let lease = match self.directory_guard.admit(
            peer,
            &intent.expected_version,
            &intent.operation,
            Instant::now(),
        ) {
            Ok(lease) => lease,
            Err(status) => return outcome(status, None),
        };
        let Ok(read) = self.bounded_directory(peer, &lease, &allowed, &scope).await else {
            return outcome("not_submitted", None);
        };
        if read.version != intent.expected_version || read.matches(&intent.change) {
            let status = if read.matches(&intent.change) {
                "confirmed"
            } else {
                "stale"
            };
            self.directory_guard
                .observe(peer, &read.version, &(), lease, Instant::now());
            return outcome(status, Some(&read));
        }
        let Ok(state) = self.client.export_account_state() else {
            return outcome("not_submitted", None);
        };
        let Ok(rpc) = read.request(&state, &intent.change) else {
            return outcome("not_submitted", None);
        };
        let guard = || {
            anyhow::ensure!(
                lease.current() && allowed.load(Ordering::Acquire) && scope.load(Ordering::Acquire),
                "Directory edit ended"
            );
            Ok(())
        };
        let sent = tokio::time::timeout(
            Duration::from_secs(20),
            self.client.contact_rpc_raw_guarded(&rpc, guard),
        )
        .await;
        match sent {
            Ok(Err(error)) if error.is::<NativeRequestNotSubmitted>() => {
                return outcome("not_submitted", None)
            }
            Ok(Ok(raw)) if matches!(receipt(&rpc, &raw, &intent.change), Ok(false)) => {
                return outcome("rejected", None)
            }
            _ => {}
        }
        // An ack never toggles local settings. Re-read even on timeout; no
        // second writer or automatic retry. WeCom deletions wait for sync.
        if !matches!(intent.change, Change::WecomRemove) {
            if let Ok(after) = self.bounded_directory(peer, &lease, &allowed, &scope).await {
                self.directory_guard
                    .observe(peer, &after.version, &(), lease, Instant::now());
                return outcome(
                    if after.matches(&intent.change) {
                        "confirmed"
                    } else {
                        "needs_review"
                    },
                    Some(&after),
                );
            }
        }
        outcome("needs_review", None)
    }
}

fn ensure_directory(ok: bool) -> Result<(), SessionError> {
    if ok {
        Ok(())
    } else {
        Err(SessionError::InvalidPage)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn directory_actions_require_explicit_membership_before_replacement() {
        let labels = vec![ContactLabel {
            id: 5,
            name: "同事".into(),
        }];
        let mut contact = crate::contact_remark::fixture_record("peer", "", 1, b"");
        assert_eq!(editable_assignment(&contact, &labels), None);
        let check = |value: &[u8]| {
            let mut record = crate::contact_remark::fixture_record("peer", "", 1, b"");
            record
                .raw
                .extend(wechat_protocol::protobuf::bytes(61, value));
            editable_assignment(&record, &labels)
        };
        assert_eq!(check(b""), Some(vec![]));
        assert_eq!(check(b"5,5"), Some(vec![5]));
        assert_eq!(check(b"5,8"), None);
        assert_eq!(check(b"5,invalid"), None);
        contact
            .raw
            .extend(wechat_protocol::protobuf::bytes(61, b"5"));
        contact
            .raw
            .extend(wechat_protocol::protobuf::bytes(61, b""));
        assert_eq!(editable_assignment(&contact, &labels), None);
    }

    #[test]
    fn directory_actions_reject_cross_scope_and_bad_labels() {
        assert!(!valid_target("self", "self"));
        assert!(!valid_target("room@chatroom", "owner"));
        assert!(!valid_target("@openim", "owner"));
        assert!(valid_target("staff@openim", "owner"));
        assert!(!valid_target("staff@kefu.openim", "owner"));
        assert!(
            serde_json::from_str::<Change>(r#"{"kind":"block","enabled":true,"peer":"x"}"#)
                .is_err()
        );
        assert!(labels::validate_label_name("x,y").is_err());
        let current = Fresh {
            peer: "".into(),
            version: "test".into(),
            profile: None,
            record: None,
            assigned: None,
            labels: vec![ContactLabel {
                id: 14,
                name: "同事".into(),
            }],
        };
        assert!(current.matches(&Change::Rename {
            id: 14,
            name: "同事".into()
        }));
        assert!(!current.matches(&Change::Delete { id: 14 }));
        assert!(!current.matches(&Change::Block { enabled: false }));
    }
}
