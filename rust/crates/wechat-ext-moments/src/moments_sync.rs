//! Account-scoped Moments sync receipts. Reading a batch never commits a cursor.
use super::{check_text, scalar32, signed_id, MAX_BODY};
use anyhow::{ensure, Result};
use std::collections::HashSet;
use wechat_protocol::moments::{self as upstream, SnsAction, SnsActionGroup};
use wechat_protocol::{protobuf as p, AccountState};

const MAX_KEY: usize = 65536;

/// Selector used for the ordinary Moments sync task, not its scheduler task ID.
pub use wechat_protocol::moments::SYNC_SELECTOR as MOMENTS_SYNC_SELECTOR;

/// One command in wire order, including unsupported command kinds.
#[derive(Clone)]
pub struct MomentsSyncCommand {
    /// Signed command identifier; 45 carries an object and 46 an action group.
    pub id: i32,
    /// Inner payload, with exactly one length-checked buffer wrapper removed.
    pub payload: Vec<u8>,
    /// Exact command envelope, including unrecognized fields.
    pub raw: Vec<u8>,
}

/// A received action group, before notification filtering or deduplication.
pub struct MomentsSyncActionGroup {
    /// Full unsigned object identifier in decimal.
    pub object_id: String,
    /// The primary action, without treating a reference action as a second event.
    pub action: MomentsSyncAction,
    /// The referenced action is not a second event.
    pub reference: Option<MomentsSyncAction>,
    /// Complete group bytes, including unrecognized extensions.
    pub raw: Vec<u8>,
}

/// Fields from a received primary action. They are data, not authorization.
pub struct MomentsSyncAction {
    /// Acting account identifier.
    pub from_username: String,
    /// Target account identifier; not necessarily the post's publisher.
    pub to_username: String,
    /// Reported sender nickname.
    pub from_nickname: String,
    /// Reported target nickname.
    pub to_nickname: String,
    /// Reported action kind: 1 is a like, 2 a comment, 4 a mention (legacy iOS: 5). Unknown kinds stay intact.
    pub kind: u32,
    /// Optional server-supplied creation seconds.
    pub created_at: Option<u32>,
    /// Ordinary comment text, if present.
    pub content: String,
    /// Referenced parent comment ID when this action is a reply.
    pub reply_comment_id: Option<i32>,
    /// Server-assigned comment ID for this action, if present.
    pub comment_id: Option<i32>,
    /// Full alternate identifiers, never narrowed to authorize a mutation.
    pub comment_id2: Option<u64>,
    pub reply_comment_id2: Option<u64>,
    /// Exact action bytes, including all identifiers and extensions.
    pub raw: Vec<u8>,
}

fn project_action(action: SnsAction, raw: Vec<u8>) -> Result<MomentsSyncAction> {
    let fields = p::decode(&raw)?;
    check_text(&fields, 1, &action.from_username, 1024)?;
    check_text(&fields, 2, &action.to_username, 1024)?;
    check_text(&fields, 3, &action.from_nickname, 1024)?;
    check_text(&fields, 4, &action.to_nickname, 1024)?;
    check_text(&fields, 8, &action.content, 65536)?;
    ensure!(
        scalar32(&fields, 5)? == Some(action.kind),
        "Missing action kind"
    );
    ensure!(
        !action.from_username.is_empty(),
        "Missing Moments action sender"
    );
    let ids = |small, large, alternate: u64| -> Result<(Option<i32>, Option<u64>)> {
        let primary = signed_id(&fields, small)?;
        let wide = match p::optional(&fields, large)? {
            Some(p::Value::Varint(_)) if alternate != 0 => Some(alternate),
            None | Some(p::Value::Varint(_)) => None,
            _ => anyhow::bail!("Invalid Moments alternate ID"),
        };
        Ok((
            primary.or_else(|| wide.and_then(|id| i32::try_from(id).ok())),
            wide,
        ))
    };
    let (reply_comment_id, reply_comment_id2) = ids(9, 12, action.reply_comment_id2)?;
    let (comment_id, comment_id2) = ids(10, 13, action.comment_id2)?;
    Ok(MomentsSyncAction {
        from_username: action.from_username,
        to_username: action.to_username,
        from_nickname: action.from_nickname,
        to_nickname: action.to_nickname,
        kind: action.kind,
        created_at: scalar32(&fields, 7)?,
        content: action.content,
        reply_comment_id,
        comment_id,
        reply_comment_id2,
        comment_id2,
        raw,
    })
}

impl MomentsSyncCommand {
    /// Parse command 46 without discarding unsupported payloads. A malformed
    /// known payload is an error, but the enclosing receipt remains available.
    /// This does not decide unread state, ownership, event novelty or delivery.
    pub fn action_group(&self) -> Result<Option<MomentsSyncActionGroup>> {
        if self.id != upstream::SYNC_CMD_ACTION_GROUP {
            return Ok(None);
        }
        ensure!(
            self.payload.len() <= MAX_BODY,
            "Moments action group too large"
        );
        let group = SnsActionGroup::decode(&self.payload)?;
        let fields = p::decode(&self.payload)?;
        ensure!(
            p::scalar(&fields, 1)? == group.id && p::data(&fields, 3)? == group.current_raw,
            "Ambiguous Moments action group"
        );
        let reference = match (group.refer, p::optional_data(&fields, 4)?) {
            (Some(refer), Some(raw)) if raw == group.refer_raw => {
                Some(project_action(refer, group.refer_raw)?)
            }
            (None, None) => None,
            _ => anyhow::bail!("Ambiguous Moments reference"),
        };
        let action = project_action(group.current, group.current_raw)?;
        Ok(Some(MomentsSyncActionGroup {
            object_id: group.id.to_string(),
            action,
            reference,
            raw: self.payload.clone(),
        }))
    }

    /// Parse command 45 (`SnsObject`) without discarding unsupported payloads.
    pub fn object(&self, own: &str) -> Result<Option<crate::MomentPost>> {
        if self.id != upstream::SYNC_CMD_OBJECT {
            return Ok(None);
        }
        ensure!(
            self.payload.len() <= MAX_BODY,
            "Moments sync object too large"
        );
        let object = upstream::SnsObject::decode(&self.payload)?;
        // Field 17 explicitly identifies a sparse, unchanged object, never a deletion.
        if object.no_change != 0 {
            let fields = p::decode(&self.payload)?;
            ensure!(
                p::scalar(&fields, 1)? == object.id
                    && scalar32(&fields, 17)? == Some(object.no_change)
                    && scalar32(&fields, 25)?.unwrap_or_default() == 0,
                "Ambiguous unchanged object"
            );
            return Ok(None);
        }
        super::project_post(&self.payload, &object, own).map(Some)
    }
}

/// Validated sync container, not a cursor acknowledgement. The host must retain
/// this account/generation-scoped raw receipt and process or retain every command
/// before atomically committing a merged cursor. Never reuse the chat SyncKey.
pub struct MomentsSyncBatch {
    /// Committed account cursor shared with NewSync (not the timeline paging token).
    pub prior_key: Vec<u8>,
    /// Returned inner key bytes. This may be a delta, not a replacement cursor.
    pub returned_key: Vec<u8>,
    /// Ordered commands, including unknown kinds and duplicates.
    pub commands: Vec<MomentsSyncCommand>,
    /// Optional response scalar, retained without inventing a polling rule.
    pub continuation_flags: Option<u32>,
    /// Exact successful response, including unknown outer fields.
    pub raw: Vec<u8>,
}

impl MomentsSyncBatch {
    /// Compute a candidate key only. No disk write, event acknowledgement, actor
    /// state mutation, automatic polling or response replay is performed.
    pub fn merged_key(&self) -> Result<Vec<u8>> {
        merge_moments_sync_key(&self.prior_key, &self.returned_key)
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Default)]
pub enum MomentsSyncWireMode {
    #[default]
    StandardEmptyKey,
    StandardCountZeroKey,
    SwappedEmptyKey,
    SwappedCountZeroKey,
}

impl MomentsSyncWireMode {
    /// The count-zero variants only change a bootstrap key. On an existing
    /// cursor they are byte-for-byte identical to their corresponding modes.
    pub fn attempts(key: &[u8], cached: Option<Self>) -> impl Iterator<Item = Self> {
        use MomentsSyncWireMode::*;
        let bootstrap = key.is_empty();
        [
            StandardEmptyKey,
            StandardCountZeroKey,
            SwappedEmptyKey,
            SwappedCountZeroKey,
        ]
        .into_iter()
        .filter(move |mode| match cached {
            Some(hit) => *mode == hit,
            None => bootstrap || matches!(mode, StandardEmptyKey | SwappedEmptyKey),
        })
    }
}

/// Build a single ordinary sync read with an explicit wire layout.
pub fn moments_sync_request_with_mode(
    state: &AccountState,
    key: &[u8],
    mode: MomentsSyncWireMode,
) -> Result<Vec<u8>> {
    ensure!(key.len() <= MAX_KEY, "Moments sync key too large");
    wechat_protocol::ordinary_identity(&state.own_username)?;
    use MomentsSyncWireMode::*;
    let key = if key.is_empty() && matches!(mode, StandardCountZeroKey | SwappedCountZeroKey) {
        &[8, 0][..]
    } else {
        key
    };
    if matches!(mode, StandardEmptyKey | StandardCountZeroKey) {
        return upstream::sync_request(state, key);
    }
    let base = wechat_protocol::wire::base_request(&state.device, state.uin, 0)?;
    p::message(&[
        p::bytes(1, &base),
        p::bytes(2, &p::buffer(key)),
        p::uint(3, MOMENTS_SYNC_SELECTOR.into()),
    ])
}

/// Build a single ordinary sync read.
/// The caller owns account/generation admission and storage of the input key.
pub fn moments_sync_request(state: &AccountState, key: &[u8]) -> Result<Vec<u8>> {
    moments_sync_request_with_mode(state, key, MomentsSyncWireMode::StandardEmptyKey)
}

/// Validate the entire command container before returning its raw receipt.
/// Known command payloads are parsed separately so an unsupported extension
/// cannot silently disappear when a cursor is advanced.
pub fn decode_moments_sync(input: &[u8], prior_key: &[u8]) -> Result<MomentsSyncBatch> {
    ensure!(input.len() <= MAX_BODY, "Moments sync response too large");
    ensure!(prior_key.len() <= MAX_KEY, "Moments sync key too large");
    let fields = p::decode(input)?;
    let decoded = wechat_protocol::moments::decode_sync(input)?;
    let mut items = decoded.commands.into_iter();
    let mut commands = Vec::new();
    if let Some(list_raw) = p::optional_data(&fields, 2)? {
        let list = p::decode(list_raw)?;
        let count = usize::try_from(p::scalar(&list, 1)?)?;
        ensure!(
            count <= upstream::MAX_SYNC_COMMANDS,
            "Moments sync command limit"
        );
        for field in list.iter().filter(|f| f.number == 2) {
            let p::Value::Bytes(raw) = &field.value else {
                anyhow::bail!("Invalid Moments command envelope");
            };
            ensure!(commands.len() < count, "Moments sync count mismatch");
            let item = items
                .next()
                .ok_or_else(|| anyhow::anyhow!("Missing Moments command"))?;
            let envelope = p::decode(raw)?;
            ensure!(
                signed_id(&envelope, 1)? == Some(item.id)
                    && p::unbuffer(p::data(&envelope, 2)?)? == item.payload,
                "Invalid Moments command envelope"
            );
            commands.push(MomentsSyncCommand {
                id: item.id,
                payload: item.payload,
                raw: raw.clone(),
            });
        }
        ensure!(commands.len() == count, "Moments sync count mismatch");
    }
    ensure!(items.next().is_none(), "Unexpected Moments command");
    let returned_key = decoded.key;
    if let Some(buffer) = p::optional_data(&fields, 4)? {
        ensure!(
            p::unbuffer(buffer)? == returned_key,
            "Invalid Moments sync key envelope"
        );
    }
    ensure!(returned_key.len() <= MAX_KEY, "Moments sync key too large");
    Ok(MomentsSyncBatch {
        prior_key: prior_key.to_vec(),
        returned_key,
        commands,
        continuation_flags: scalar32(&fields, 3)?,
        raw: input.to_vec(),
    })
}

fn validate_key(input: &[u8]) -> Result<()> {
    ensure!(input.len() <= MAX_KEY, "Moments sync key too large");
    let fields = p::decode(input)?;
    let count = usize::try_from(p::scalar(&fields, 1)?)?;
    ensure!(
        count <= 256 && fields.len() == count + 1,
        "Invalid Moments key count"
    );
    // Upstream owns scalar decoding and unsigned bounds. apply_cursor skips
    // parsing on first/empty keys, and otherwise drops unknown fields, so
    // guard the lossless shape and uniqueness even on those two fast paths.
    let pairs = wechat_protocol::wire::decode_cursor(input)?;
    ensure!(pairs.len() == count, "Unsupported Moments key extension");
    let mut seen = HashSet::new();
    for (key, _) in pairs {
        ensure!(seen.insert(key), "Duplicate Moments key pair");
    }
    for field in fields.iter().filter(|f| f.number == 2) {
        let p::Value::Bytes(raw) = &field.value else {
            anyhow::bail!("Invalid Moments key pair")
        };
        // decode_cursor already required both fields 1 and 2.
        ensure!(
            p::decode(raw)?.len() == 2,
            "Unsupported Moments key pair extension"
        );
    }
    Ok(())
}

/// Merge supported count1/pairs2 keys by unsigned key, taking the maximum u32
/// value for each pair and serializing in key order. Empty returned bytes retain
/// the prior key; a first valid key is preserved verbatim. Reject unsupported
/// extensions rather than dropping them. The caller still owns the raw receipt
/// if this conservative merge fails; never reset a key on a parse failure.
pub fn merge_moments_sync_key(prior: &[u8], returned: &[u8]) -> Result<Vec<u8>> {
    ensure!(
        prior.len() <= MAX_KEY && returned.len() <= MAX_KEY,
        "Moments sync key too large"
    );
    if !prior.is_empty() {
        validate_key(prior)?;
    }
    if !returned.is_empty() {
        validate_key(returned)?;
    }
    let merged = wechat_protocol::wire::apply_cursor(prior, returned, 0)?;
    if !merged.is_empty() {
        ensure!(
            p::scalar(&p::decode(&merged)?, 1)? <= 256,
            "Moments key pair limit"
        );
    }
    Ok(merged)
}
