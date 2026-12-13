//! iOS display projection of the upstream Channels contact card.
use serde::{Deserialize, Serialize};

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ChannelsContactCard {
    pub username: String,
    pub nickname: Option<String>,
    pub avatar: Option<String>,
    pub verified: bool,
    pub cert_info: Option<String>,
}

pub fn parse_channels_contact_card(app: roxmltree::Node<'_, '_>) -> Option<ChannelsContactCard> {
    let node = app.document().input_text().get(app.range())?;
    if node.len() > 256 * 1024 {
        return None;
    }
    let card = wechat_protocol::contact_card::parse_channels_card(&format!("<msg>{node}</msg>"))?;
    let avatar = card
        .small_head_url
        .filter(|s| s.len() <= 8192 && (s.starts_with("http://") || s.starts_with("https://")));
    Some(ChannelsContactCard {
        username: card.username,
        nickname: card.nickname,
        avatar,
        verified: card.verified.unwrap_or(false),
        cert_info: card.cert_info,
    })
}
