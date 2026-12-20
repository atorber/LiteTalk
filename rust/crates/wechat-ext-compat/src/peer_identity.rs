//! Identifier-only presentation facts; these grant no membership or send permission.

/// Recognize a built-in system peer before applying group or contact filters.
pub fn is_builtin_peer(id: &str) -> bool {
    matches!(
        id,
        "filehelper"
            | "weixin"
            | "weibo"
            | "fmessage"
            | "floatbottle"
            | "medianote"
            | "qmessage"
            | "tmessage"
            | "masssendapp"
            | "newsapp"
            | "blogapp"
            | "qqmail"
            | "qqsync"
            | "lbsapp"
            | "shakeapp"
            | "brandsessionholder"
            | "brandservicesessionholder"
            | "appbrandcustomerservicemsg"
            | "service_officialaccounts"
            | "notifymessage"
            | "notification_messages"
            | "@placeholder_foldgroup"
            | "@opencustomerservicemsg"
            | "wa_app_kefu_message"
            | "wxzhifu"
            | "gh_22b87fa7cb3c"
            | "gh_43f2581f6fd6"
            | "gh_3dfda90e39d6"
            | "gh_25d9ac85a4bc"
            | "gh_579db1f2cf89"
    )
}

/// Recognize built-in system peers that have server-provided avatars via `getcontact` or `batchgetheadimg`.
pub fn is_server_avatar_builtin_peer(id: &str) -> bool {
    matches!(
        id,
        "filehelper"
            | "weixin"
            | "weibo"
            | "fmessage"
            | "floatbottle"
            | "medianote"
            | "qmessage"
            | "tmessage"
            | "masssendapp"
            | "newsapp"
            | "blogapp"
            | "qqmail"
            | "qqsync"
            | "lbsapp"
            | "shakeapp"
            | "brandsessionholder"
            | "brandservicesessionholder"
            | "appbrandcustomerservicemsg"
            | "service_officialaccounts"
            | "notifymessage"
            | "notification_messages"
            | "wa_app_kefu_message"
            | "wxzhifu"
            | "gh_22b87fa7cb3c"
            | "gh_43f2581f6fd6"
            | "gh_3dfda90e39d6"
            | "gh_25d9ac85a4bc"
            | "gh_579db1f2cf89"
    )
}

/// Recognize an OpenIM customer-service peer (`@kefu.openim`).
pub fn is_openim_kefu_peer(id: &str) -> bool {
    id.len() <= 256
        && id
            .strip_suffix("@kefu.openim")
            .is_some_and(|prefix| !prefix.is_empty() && !prefix.contains('@'))
        && !id.chars().any(|c| c.is_control() || c.is_whitespace())
}

/// Recognize a group-shaped identity across the supported namespaces.
pub fn is_group_peer(id: &str) -> bool {
    wechat_protocol::favorites::is_group(id)
        && !id.starts_with('@')
        && id.matches('@').count() == 1
        && !id.chars().any(|c| c.is_control() || c.is_whitespace())
}

/// Reject all supported room families and malformed room-like IDs on
/// direct-only paths. This never authorizes sending to a group.
pub fn is_group_or_ambiguous(id: &str) -> bool {
    wechat_protocol::favorites::is_group(id)
        || ["@chatroom", "@im.chatroom", "@qy_g"]
            .iter()
            .any(|tag| id.contains(tag))
}

pub fn ambiguous_group_peer(id: &str) -> bool {
    is_group_or_ambiguous(id) && !is_group_peer(id)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn room_markers_require_an_exact_namespace_and_nonempty_id() {
        for suffix in ["@chatroom", "@im.chatroom", "@qy_g"] {
            let room = format!("fixture{suffix}");
            assert!(is_group_peer(&room));
            assert!(!ambiguous_group_peer(&room));
            for bad in [
                suffix.to_owned(),
                format!("{room}.extra"),
                format!("peer@openim{suffix}"),
            ] {
                assert!(!is_group_peer(&bad));
                assert!(ambiguous_group_peer(&bad));
            }
        }
        assert!(!is_group_peer("peer@openim"));
        assert!(!ambiguous_group_peer("peer@openim"));
    }
}
