//! iOS label limit and account-scoped submission; the wire format belongs to upstream.
use anyhow::{ensure, Result};
use wechat_ext_rpc::ExtensionRpcSession;
use wechat_protocol::{contact_labels as labels, ContactRecord, MAX_MESSAGE_BYTES};

pub fn label_ids(record: &ContactRecord) -> Result<Vec<u32>> {
    let raw = labels::contact_label_list(record)?.unwrap_or_default();
    let mut ids = labels::parse_label_ids(&raw)?;
    ids.truncate(256);
    Ok(ids)
}

pub async fn fetch_contact_labels_guarded<F>(
    rpc: &ExtensionRpcSession,
    before_submit: F,
) -> Result<Vec<labels::ContactLabel>>
where
    F: FnOnce() -> Result<()>,
{
    let request = labels::label_list_request(&rpc.export_account_state()?)?;
    let raw = rpc
        .run_guarded(before_submit, |client| async move {
            client.contact_rpc_raw(&request).await
        })
        .await?;
    ensure!(
        raw.len() <= MAX_MESSAGE_BYTES,
        "Contact label response exceeds bound"
    );
    labels::decode_label_list(&raw)
}
