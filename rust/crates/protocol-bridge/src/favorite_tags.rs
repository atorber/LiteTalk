//! Selector 4 is a separate ID catalog. It must never be fed the item or
//! message cursor, and a display name alone cannot authorize a global edit.
use super::{content::document, *};
use anyhow::{ensure, Context};
use serde::Deserialize;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::BTreeSet;
use wechat_protocol::favorites as fav;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct CatalogRequest {
    item: Option<CloudFavoriteTagIndexTarget>,
    edit: Option<Edit>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Edit {
    operation: String,
    revision: String,
    change: Change,
}

#[derive(Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case", deny_unknown_fields)]
enum Change {
    Rename { id: u32, name: String },
    Delete { id: u32 },
    Bind { id: u32 },
    Unbind { id: u32 },
    Create { name: String },
}

#[derive(Clone, Default)]
pub(crate) struct Catalog {
    cursor: Vec<u8>,
    removed: BTreeMap<u32, u32>,
    labels: BTreeMap<u32, (u32, String)>,
    item: Option<u32>,
    membership: BTreeSet<u32>,
    stamp: String,
}

fn valid_name(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= 80
        && super::clean(name, 80) == name
        && !name.chars().any(char::is_control)
}

impl Catalog {
    fn apply(&mut self, updates: Vec<fav::FavoriteTagChange>) -> anyhow::Result<()> {
        for update in updates {
            ensure!(update.id > 0, "missing tag ID");
            if let Some((seq, previous)) = self.labels.get(&update.id) {
                ensure!(
                    update.seq > *seq
                        || (update.seq == *seq && !update.deleted && previous == &update.name),
                    "conflicting tag revision"
                );
            }
            if let Some(seq) = self.removed.get(&update.id) {
                ensure!(
                    update.seq > *seq || (update.seq == *seq && update.deleted),
                    "resurrected tag"
                );
            }
            if update.deleted {
                self.labels.remove(&update.id);
                self.removed.insert(update.id, update.seq);
                ensure!(self.removed.len() <= 4096, "too many deleted tags");
            } else {
                self.removed.remove(&update.id);
                ensure!(valid_name(&update.name), "unreadable tag");
                self.labels.insert(update.id, (update.seq, update.name));
                ensure!(self.labels.len() <= 512, "too many tags");
            }
        }
        Ok(())
    }

    fn page(&mut self, page: fav::FavoriteSyncPage) -> anyhow::Result<bool> {
        ensure!(
            page.items.is_empty() && page.skipped.is_empty(),
            "incomplete tag sync"
        );
        let more = page.continues();
        if page.stores_key() {
            ensure!(
                page.next_key.len() <= 8192
                    && (!more || !page.next_key.is_empty() && page.next_key != self.cursor),
                "invalid tag cursor"
            );
            self.apply(page.tags)?;
            self.cursor = page.next_key;
        }
        Ok(more)
    }

    fn membership(&self, detail: &Detail) -> anyhow::Result<BTreeSet<u32>> {
        ensure!(
            !detail.deleted && detail.id > 0 && detail.sequence > 0,
            "missing favorite"
        );
        let doc = document(&detail.content).context("unreadable favorite")?;
        let root = doc.root_element();
        ensure!(
            root.tag_name().namespace().is_none()
                && !root.children().any(|n| n.is_element()
                    && ["tag", "tagid"]
                        .iter()
                        .any(|s| n.tag_name().name().eq_ignore_ascii_case(s))),
            "unscoped tag"
        );
        let mut by_id = BTreeSet::new();
        let mut by_name = BTreeSet::new();
        for (list, child) in [("taglist", "tag"), ("tagidlist", "tagid")] {
            let mut matches = root
                .children()
                .filter(|n| n.is_element() && n.tag_name().name().eq_ignore_ascii_case(list));
            let Some(parent) = matches.next() else {
                continue;
            };
            ensure!(
                matches.next().is_none()
                    && parent.has_tag_name(list)
                    && parent.tag_name().namespace().is_none()
                    && parent.attributes().len() == 0,
                "ambiguous tag list"
            );
            for row in parent
                .children()
                .filter(|n| !(n.is_text() && n.text().unwrap_or("").trim().is_empty()))
            {
                ensure!(
                    row.has_tag_name(child)
                        && row.tag_name().namespace().is_none()
                        && row.attributes().len() == 0
                        && row.children().all(|n| n.is_text())
                        && row.children().count() == 1,
                    "malformed tag"
                );
                let value = row.text().context("missing tag")?;
                if list == "tagidlist" {
                    let id = value.parse::<u32>()?;
                    ensure!(
                        id.to_string() == value
                            && self.labels.contains_key(&id)
                            && by_id.insert(id),
                        "unknown tag ID"
                    );
                } else {
                    let id = self.id_for(value).context("unknown tag name")?;
                    ensure!(by_name.insert(id), "duplicate tag name");
                }
            }
        }
        ensure!(
            by_id.is_empty() || by_name.is_empty() || by_name == by_id,
            "inconsistent membership"
        );
        let membership = if by_id.is_empty() { by_name } else { by_id };
        ensure!(membership.len() <= 12, "too many bound tags");
        Ok(membership)
    }

    // For list/search only. An ID projection is not an ordered tag list
    // and must not enable the separate full replacement editor.
    pub(super) fn names(&self, detail: &Detail) -> Option<Vec<String>> {
        self.membership(detail)
            .ok()?
            .into_iter()
            .map(|id| self.labels.get(&id).map(|(_, name)| name.clone()))
            .collect()
    }

    fn attach(&mut self, detail: &Detail) -> anyhow::Result<()> {
        self.membership = self.membership(detail)?;
        self.item = Some(detail.id);
        self.stamp = assets::revision(detail);
        Ok(())
    }

    fn id_for(&self, name: &str) -> Option<u32> {
        self.labels
            .iter()
            .find(|(_, (_, value))| value == name)
            .map(|(id, _)| *id)
    }

    fn revision(&self) -> anyhow::Result<String> {
        let material =
            serde_json::to_vec(&(&self.labels, &self.item, &self.membership, &self.stamp))?;
        Ok(hex::encode(Sha256::digest(material)))
    }

    fn view(&self) -> anyhow::Result<Value> {
        let rows: Vec<_> = self
            .labels
            .iter()
            .map(|(id, (_, name))| {
                json!({
                    "id":id,"name":name,"bound":self.item.map(|_| self.membership.contains(id))
                })
            })
            .collect();
        Ok(json!({"revision":self.revision()?,"item":self.item,"rows":rows}))
    }

    fn check(&self, edit: &Edit) -> anyhow::Result<u32> {
        ensure!(edit.revision == self.revision()?, "tag catalog changed");
        let available = |name: &str| {
            valid_name(name)
                && name.chars().count() <= fav::TAG_NAME_LIMIT
                && self.id_for(name).is_none()
        };
        match &edit.change {
            Change::Rename { id, name } => {
                ensure!(
                    self.item.is_none() && self.labels.contains_key(id) && available(name),
                    "invalid rename"
                );
                Ok(*id)
            }
            Change::Delete { id } => {
                ensure!(
                    self.item.is_none() && self.labels.contains_key(id),
                    "invalid deletion"
                );
                Ok(*id)
            }
            Change::Bind { id } | Change::Unbind { id } => {
                let bind = matches!(edit.change, Change::Bind { .. });
                ensure!(
                    self.labels.contains_key(id)
                        && self.membership.contains(id) != bind
                        && (!bind || self.membership.len() < 12),
                    "invalid tag binding"
                );
                self.item.context("no item")
            }
            Change::Create { name } => {
                ensure!(
                    available(name) && self.membership.len() < 12 && self.labels.len() < 512,
                    "invalid tag"
                );
                self.item.context("no item")
            }
        }
    }

    fn confirms(&self, change: &Change) -> bool {
        match change {
            Change::Rename { id, name } => self.id_for(name) == Some(*id),
            Change::Delete { id } => !self.labels.contains_key(id),
            Change::Bind { id } => self.membership.contains(id),
            Change::Unbind { id } => self.labels.contains_key(id) && !self.membership.contains(id),
            Change::Create { name } => self
                .id_for(name)
                .is_some_and(|id| self.membership.contains(&id)),
        }
    }
}

pub(super) fn uses_ids(detail: &Detail) -> bool {
    if detail.deleted || detail.sequence == 0 || !detail.content.windows(7).any(|p| p == b"<tagid>")
    {
        return false;
    }
    document(&detail.content).is_some_and(|doc| {
        doc.root_element().children().any(|node| {
            node.has_tag_name("tagidlist") && node.children().any(|n| n.has_tag_name("tagid"))
        })
    })
}

impl NativeSession {
    // At most one incremental tag stream per detail batch, and none for
    // text-only metadata. Catalog failure must not advance a tag checkpoint
    // or discard a fully verified item page.
    pub(super) async fn project_catalog(
        &self,
        details: &BTreeMap<u32, Detail>,
        current: impl Fn() -> bool + Send + Clone + 'static,
    ) -> BTreeMap<u32, Option<Vec<String>>> {
        let tagged = details.values().filter(|d| uses_ids(d)).collect::<Vec<_>>();
        if tagged.is_empty() {
            return BTreeMap::new();
        }
        let catalog = self.read_catalog(None, false, current).await.ok();
        tagged
            .into_iter()
            .map(|d| (d.id, catalog.as_ref().and_then(|c| c.names(d))))
            .collect()
    }

    pub(super) async fn read_catalog(
        &self,
        item: Option<&CloudFavoriteTagIndexTarget>,
        after: bool,
        current: impl Fn() -> bool + Send + Clone + 'static,
    ) -> anyhow::Result<Catalog> {
        let mut catalog = self
            .favorite_tags
            .lock()
            .map_err(|_| anyhow::anyhow!("tag store unavailable"))?
            .clone();
        let mut history = HashSet::new();
        for page_number in 0..16 {
            let key = catalog.cursor.clone();
            ensure!(current() && history.insert(key.clone()), "tag sync stopped");
            let page = self
                .rpc
                .run_guarded(
                    || {
                        ensure!(current(), "tag scope ended");
                        Ok(())
                    },
                    |client| async move {
                        client
                            .favorites_sync_page(
                                fav::FavoriteSyncSelector::Tags,
                                &key,
                                fav::FavoriteSyncScene::Opened,
                            )
                            .await
                    },
                )
                .await?;
            ensure!(current(), "tag scope ended");
            if !catalog.page(page)? {
                break;
            }
            ensure!(page_number < 15, "tag cursor limit");
        }
        let names: BTreeSet<_> = catalog.labels.values().map(|(_, n)| n.as_str()).collect();
        ensure!(names.len() == catalog.labels.len(), "ambiguous tag names");
        ensure!(current(), "tag scope ended");
        // Publish only a complete, unambiguous stream. Never retain a
        // membership result or a user-confirmation snapshot in the cache.
        *self
            .favorite_tags
            .lock()
            .map_err(|_| anyhow::anyhow!("tag store unavailable"))? = if catalog.cursor.is_empty() {
            Catalog::default()
        } else {
            catalog.clone()
        };
        if let Some(target) = item {
            let detail = self
                .fresh_favorite(target.id, current.clone())
                .await
                .map_err(|_| anyhow::anyhow!("no item"))?;
            ensure!(
                target.sequence > 0
                    && (detail.sequence == target.sequence
                        || after && detail.sequence > target.sequence),
                "stale item"
            );
            catalog.attach(&detail)?;
        }
        ensure!(current(), "tag scope ended");
        Ok(catalog)
    }

    pub(crate) async fn cloud_favorite_catalog(
        &mut self,
        expected: &str,
        request: CatalogRequest,
        allowed: Arc<AtomicBool>,
        scope: Arc<AtomicBool>,
        foreground: Arc<AtomicBool>,
        scene: Arc<AtomicBool>,
    ) -> Result<Value, SessionError> {
        let current = self.favorite_current(expected, allowed, scope, foreground)?;
        let current = move || current() && scene.load(Ordering::Acquire);
        let response = |status: &str, id: Option<u32>| {
            json!({"kind":"cloud_favorite_write","account":expected,
            "cloudFavoriteWrite":{"outcome":status,"id":id}})
        };
        let unsent = || response("not_submitted", None);
        if request.edit.as_ref().is_some_and(|edit| {
            !super::notes::hex_token(&edit.operation, 32)
                || !super::notes::hex_token(&edit.revision, 64)
                || self.favorites_writes.len() >= 512
                || self.favorites_writes.contains(&edit.operation)
        }) {
            return Ok(unsent());
        }
        if request
            .item
            .as_ref()
            .is_some_and(|row| row.id == 0 || row.sequence == 0)
        {
            return Err(SessionError::InvalidPage);
        }
        let catalog = self
            .read_catalog(request.item.as_ref(), false, current.clone())
            .await;
        let Some(edit) = request.edit else {
            let view = catalog.and_then(|c| c.view()).map_err(classify)?;
            return Ok(
                json!({"kind":"cloud_favorite_catalog","account":expected,"cloudFavoriteCatalog":view}),
            );
        };
        let Ok(catalog) = catalog else {
            return Ok(unsent());
        };
        let Ok(target) = catalog.check(&edit) else {
            return Ok(unsent());
        };
        if !current() || !self.favorites_writes.insert(edit.operation) {
            return Ok(unsent());
        }
        let submitted = AtomicBool::new(false);
        let before = || {
            ensure!(current(), "tag scope ended");
            submitted.store(true, Ordering::Release);
            Ok(())
        };
        let outcome = match &edit.change {
            Change::Rename { id, name } => {
                let rename = fav::FavoriteTagRename {
                    id: *id,
                    name: name.clone(),
                };
                self.rpc
                    .run_guarded(before, |client| async move {
                        client.favorites_rename_tags(&[rename]).await
                    })
                    .await
            }
            Change::Delete { id } => {
                self.rpc
                    .run_guarded(before, |client| async move {
                        client.favorites_delete_tags(&[*id]).await
                    })
                    .await
            }
            change => {
                let (tag, name) = match change {
                    Change::Create { name } => (0, name.clone()),
                    Change::Bind { id } | Change::Unbind { id } => {
                        let Some((_, name)) = catalog.labels.get(id) else {
                            return Ok(unsent());
                        };
                        (*id, name.clone())
                    }
                    _ => return Ok(unsent()),
                };
                let operation = if matches!(change, Change::Unbind { .. }) {
                    fav::FavoriteTagOperation::Unbind
                } else {
                    fav::FavoriteTagOperation::Bind
                };
                let binding = fav::FavoriteTagBinding {
                    item: target,
                    tag,
                    name,
                    operation,
                };
                self.rpc
                    .run_guarded(before, |client| async move {
                        client.favorites_bind_tags(&[binding]).await
                    })
                    .await
            }
        };
        let uncertain = || response("needs_review", None);
        let Ok(reply) = outcome else {
            return Ok(if submitted.load(Ordering::Acquire) {
                uncertain()
            } else {
                unsent()
            });
        };
        if request.item.is_none() {
            let [result] = reply.results.as_slice() else {
                return Ok(uncertain());
            };
            if result.id != target || result.ret.is_none() {
                return Ok(uncertain());
            }
            if !result.applied() {
                return Ok(response("rejected", None));
            }
        }
        let verified = self
            .read_catalog(request.item.as_ref(), true, current.clone())
            .await;
        Ok(
            if current()
                && verified.is_ok_and(|c| {
                    c.confirms(&edit.change)
                        && match &edit.change {
                            Change::Bind { id } | Change::Unbind { id } => {
                                c.labels.get(id).map(|r| &r.1)
                                    == catalog.labels.get(id).map(|r| &r.1)
                            }
                            Change::Create { name } => reply.tags.iter().any(|row| {
                                !row.deleted && &row.name == name && c.id_for(name) == Some(row.id)
                            }),
                            Change::Delete { id } => catalog
                                .labels
                                .get(id)
                                .is_some_and(|r| c.id_for(&r.1).is_none()),
                            Change::Rename { .. } => true,
                        }
                })
            {
                response("accepted", Some(target))
            } else {
                uncertain()
            },
        )
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn tags() -> Catalog {
        let mut catalog = Catalog::default();
        catalog
            .apply(vec![
                fav::FavoriteTagChange {
                    id: 8,
                    name: "Work".into(),
                    seq: 2,
                    deleted: false,
                },
                fav::FavoriteTagChange {
                    id: 9,
                    name: "Home".into(),
                    seq: 4,
                    deleted: false,
                },
            ])
            .unwrap();
        catalog
    }

    #[test]
    fn cloud_catalog_empty_pages_keep_the_cursor_and_tombstones_never_roll_back() {
        let mut list = tags();
        list.cursor = vec![5];
        let page = |tags, key| fav::FavoriteSyncPage {
            items: vec![],
            tags,
            skipped: vec![],
            next_key: vec![key],
            more: true,
            raw: vec![],
        };
        assert!(!list.page(page(vec![], 8)).unwrap());
        assert_eq!(list.cursor, vec![5]);
        let remove = fav::FavoriteTagChange {
            id: 8,
            name: String::new(),
            seq: 3,
            deleted: true,
        };
        assert!(list.page(page(vec![remove.clone()], 5)).is_err());
        assert!(list.labels.contains_key(&8));
        assert!(list.page(page(vec![remove], 6)).unwrap());
        assert_eq!(list.cursor, vec![6]);
        assert!(!list.labels.contains_key(&8));
        assert!(list
            .apply(vec![fav::FavoriteTagChange {
                id: 8,
                name: "Old".into(),
                seq: 2,
                deleted: false
            }])
            .is_err());
        let mut unknown = page(vec![], 7);
        unknown.skipped.push(fav::FavoriteSkippedCommand {
            id: 999,
            payload: vec![],
            reason: fav::FavoriteSkipReason::Malformed,
        });
        assert!(list.page(unknown).is_err());
        assert_eq!(list.cursor, vec![6]);
    }

    #[test]
    fn cloud_catalog_global_actions_cannot_target_items_or_changed_versions() {
        let mut list = tags();
        let edit = |change| Edit {
            operation: "a".repeat(32),
            revision: tags().revision().unwrap(),
            change,
        };
        let rename = edit(Change::Rename {
            id: 8,
            name: "Now".into(),
        });
        assert_eq!(list.check(&rename).unwrap(), 8);
        assert!(list
            .check(&edit(Change::Rename {
                id: 8,
                name: "Home".into()
            }))
            .is_err());
        assert!(list.check(&edit(Change::Unbind { id: 8 })).is_err());
        list.apply(vec![fav::FavoriteTagChange {
            id: 8,
            name: "Now".into(),
            seq: 3,
            deleted: false,
        }])
        .unwrap();
        assert!(list.confirms(&rename.change));
        assert!(list.check(&edit(Change::Delete { id: 8 })).is_err());
    }

    #[test]
    fn cloud_catalog_binding_needs_complete_consistent_membership() {
        let detail = |s: &str| Detail {
            id: 33,
            sequence: 7,
            deleted: false,
            updated: 9,
            content: format!("<favitem>{s}</favitem>").into_bytes(),
        };
        let mut catalog = tags();
        catalog
            .attach(&detail("<tagidlist><tagid>8</tagid></tagidlist>"))
            .unwrap();
        let by_id = detail("<tagidlist><tagid>8</tagid></tagidlist>");
        assert!(uses_ids(&by_id));
        assert_eq!(catalog.names(&by_id).unwrap(), vec!["Work"]);
        assert!(!uses_ids(&detail("<taglist><tag>Work</tag></taglist>")));
        assert!(catalog
            .names(&detail("<tagidlist><tagid flag='1'>8</tagid></tagidlist>"))
            .is_none());
        assert!(catalog.names(&detail("<tagid>8</tagid>")).is_none());
        assert!(catalog
            .names(&detail(
                "<taglist><tag>Home</tag></taglist><tagidlist><tagid>8</tagid></tagidlist>"
            ))
            .is_none());
        let edit = |change| Edit {
            operation: "a".repeat(32),
            revision: catalog.revision().unwrap(),
            change,
        };
        assert!(catalog.check(&edit(Change::Delete { id: 8 })).is_err());
        assert!(catalog.check(&edit(Change::Bind { id: 8 })).is_err());
        assert_eq!(catalog.check(&edit(Change::Bind { id: 9 })).unwrap(), 33);
        assert_eq!(catalog.check(&edit(Change::Unbind { id: 8 })).unwrap(), 33);
        assert_eq!(
            catalog
                .check(&edit(Change::Create { name: "New".into() }))
                .unwrap(),
            33
        );
        assert!(tags()
            .attach(&detail("<tagidlist><tagid>7</tagid></tagidlist>"))
            .is_err());
        assert!(tags()
            .attach(&detail(
                "<tagidlist><tagid>8</tagid></tagidlist><taglist><tag>Home</tag></taglist>"
            ))
            .is_err());
        assert!(tags().attach(&detail("<taglist/><taglist/>")).is_err());
    }
}
