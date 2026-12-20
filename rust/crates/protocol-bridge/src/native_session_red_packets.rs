use super::*;
use base64::{engine::general_purpose::STANDARD, Engine};
use serde_json::{json, Value};
use wechat_protocol::red_packets as rp;

#[derive(Debug, serde::Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case", deny_unknown_fields)]
pub(crate) enum RedPacketCommand {
    Check {},
    Open {},
    Detail {
        page: Option<rp::RedPacketDetailPage>,
    },
}

fn refusal(reply: &rp::RedPacketOpenReply) -> Option<&'static str> {
    if !reply.base.result.succeeded() {
        Some("refused")
    } else if reply
        .real_name_info
        .as_ref()
        .is_some_and(|v| matches!(v.guide_flag, 1 | 2))
    {
        Some("realName")
    } else if reply.intercept.as_ref().is_some_and(|v| v.win_type != 0) {
        Some("intercepted")
    } else if reply
        .jump_remind
        .as_ref()
        .is_some_and(|v| !v.wording.trim().is_empty())
    {
        Some("phone")
    } else {
        None
    }
}

// Payment notices may wrap the sender in a custom link. Never forward
// markup, link targets or control sequences to the sheet.
fn notice(raw: &str) -> Option<String> {
    if raw.len() > 16 * 1024 {
        return None;
    }
    let mut text = String::new();
    let mut rest = raw;
    while let Some((prefix, tag)) = rest.split_once('<') {
        if !tag.starts_with(|c: char| c.is_ascii_alphabetic() || matches!(c, '/' | '_')) {
            return None;
        }
        text.push_str(prefix);
        rest = tag.split_once('>')?.1;
    }
    text.push_str(rest);
    let text = text.trim();
    if text.is_empty()
        || text.contains('>')
        || text.contains("://")
        || text
            .chars()
            .any(|c| c.is_control() && !matches!(c, '\n' | '\r' | '\t'))
    {
        return None;
    }
    Some(text.to_owned())
}

// Only project display fields. Timing identifiers and verification URLs stay native.
fn status(base: &rp::RedPacketBase, sender: &str, outcome: &str) -> Value {
    // Viewing receipts and skipping the envelope are different permissions.
    let can_view = base.receive_status == 2
        || base.is_sender
        || base.hb_type == 1
        || (base.hb_type == 3 && base.hb_status == 4);
    json!({"outcome":outcome,"sender":sender.trim(),"senderID":base.sender_username.trim(),"wishing":base.wishing,
        "canViewDetail":can_view,"isSender":base.is_sender,
        "status":base.status_message,"hbStatus":base.hb_status,"receiveStatus":base.receive_status})
}

fn cover(reply: &rp::RedPacketReceiveReply, reconciling: bool) -> Value {
    let base = &reply.base;
    if !base.result.succeeded() {
        return json!({"outcome":if reconciling {"unknown"} else {"refused"}});
    }
    let outcome = if base.receive_status == 2 {
        "opened"
    } else if matches!(base.hb_status, 4..=6) {
        "settled"
    } else if reconciling {
        return json!({"outcome":"unknown"});
    } else if reply.can_open() {
        "available"
    } else {
        "unavailable"
    };
    let mut view = status(base, &reply.sender_nickname, outcome);
    view["extraMessage"] = json!(notice(&reply.extra_message));
    view["showDetail"] = json!(reply.skips_cover());
    view
}

fn detail(base: &rp::RedPacketBase, data: &rp::RedPacketDetailData, offset: u32) -> Value {
    let mut view = status(base, &data.sender_nickname, "detail");
    let records: Vec<_> = data
        .records
        .iter()
        .map(|r| {
            json!({
                "name":r.receive_name.trim(), "amount":r.amount, "time":r.receive_time.trim(),
                "username":r.username.trim(), "gameTips":r.game_tips.trim(),
                "id": if r.receive_id.is_empty() { &r.receive_open_id } else { &r.receive_id }
            })
        })
        .collect();
    let loaded = offset.saturating_add(records.len() as u32);
    if loaded < data.received_count.max(0) as u32 {
        if let Some(ts) = data
            .records
            .last()
            .map(|r| r.receive_time.trim())
            .filter(|s| {
                !s.is_empty()
                    && s.len() <= 64
                    && !s.chars().any(|c| c.is_control() || c.is_whitespace())
            })
        {
            view["page"] = json!(rp::RedPacketDetailPage {
                offset: loaded,
                before_timestamp: ts.to_owned()
            });
        }
    }
    view["headTitle"] = json!(data.head_title.trim());
    view["changeWording"] = json!(data.change_wording.trim());
    view["records"] = json!(records);
    view["amount"] = json!(data.amount);
    view["received"] = json!(data.received_count);
    view["total"] = json!(data.total_count);
    view["totalAmount"] = json!(data.total_amount);
    view["receivedAmount"] = json!(data.received_amount);
    view
}

impl NativeSession {
    pub(crate) async fn red_packet_rpc(
        &mut self,
        account: String,
        peer: String,
        message_id: String,
        packet: String,
        payment_key: String,
        command: RedPacketCommand,
        fences: [Arc<AtomicBool>; 4],
    ) -> Result<Value, SessionError> {
        self.ensure_identity()?;
        if account != self.expected_account || packet.len() > crate::pictures::MAX_PACKET * 2 {
            return Err(SessionError::InvalidConfiguration);
        }
        let packet = STANDARD
            .decode(packet)
            .map_err(|_| SessionError::InvalidConfiguration)?;
        if packet.is_empty() || packet.len() > crate::pictures::MAX_PACKET {
            return Err(SessionError::InvalidConfiguration);
        }
        let (send_id, channel_id, native_url, key) =
            crate::message_projection::extract_red_packet_params(
                &packet,
                &account,
                &peer,
                &message_id,
            )
            .ok_or(SessionError::InvalidConfiguration)?;
        let red = rp::RedPacketRef {
            send_id,
            channel_id,
            native_url,
            chat: peer,
        };
        if key != payment_key || red.validate().is_err() {
            return Err(SessionError::InvalidConfiguration);
        }
        let lease = self.client.account_lease().map_err(classify)?;
        let current = || lease.current() && fences.iter().all(|v| v.load(Ordering::Acquire));
        let guard = || {
            if current() {
                Ok(())
            } else {
                Err(anyhow::anyhow!("Red packet authorization ended")
                    .context(NativeRequestNotSubmitted))
            }
        };
        let finish = |view: Value| {
            if !current() {
                return Err(SessionError::Terminal);
            }
            Ok(
                json!({"kind":"payment_reply","account":account,"paymentKey":key,"redPacketReply":view}),
            )
        };
        let matches =
            |base: &rp::RedPacketBase| base.send_id.is_empty() || base.send_id == red.send_id;
        if let RedPacketCommand::Detail { page } = command {
            let offset = page.as_ref().map_or(0, |p| p.offset);
            let req = rp::RedPacketDetailRequest {
                red_packet: red.clone(),
                limit: rp::DEFAULT_DETAIL_LIMIT,
                page,
            };
            req.validate()
                .map_err(|_| SessionError::InvalidConfiguration)?;
            let reply = self
                .rpc
                .run_guarded(guard, |client| async move {
                    client.query_red_packet_detail(&req).await
                })
                .await
                .map_err(classify)?;
            if !matches(&reply.base) || !reply.base.result.succeeded() {
                return finish(json!({"outcome":"refused"}));
            }
            return finish(detail(&reply.base, &reply.detail, offset));
        }
        let receive = || {
            let target = &red;
            self.rpc.run_guarded(guard, move |client| async move {
                client.receive_red_packet(target).await
            })
        };
        let fresh = match receive().await {
            Ok(v) if matches(&v.base) => v,
            Err(e) if is_session_rejected(&e) => return Err(SessionError::ServiceRequiresApproval),
            Err(_) if matches!(command, RedPacketCommand::Check {}) => {
                return Err(SessionError::TransportUnavailable);
            }
            _ => return finish(json!({"outcome":"notSubmitted"})),
        };
        if !matches!(command, RedPacketCommand::Open {}) || !fresh.can_open() {
            return finish(cover(&fresh, false));
        }
        let req = rp::RedPacketOpenRequest {
            red_packet: red.clone(),
            timing_identifier: fresh.timing_identifier,
            nickname: None,
        };
        if req.validate().is_err() {
            return finish(json!({"outcome":"notSubmitted"}));
        }
        // Exactly one write. A lost or inconsistent receipt only permits a read.
        match self
            .rpc
            .run_guarded(
                guard,
                |client| async move { client.open_red_packet(&req).await },
            )
            .await
        {
            Ok(v)
                if matches(&v.base)
                    && (v.session_username.is_empty() || v.session_username == red.chat) =>
            {
                if let Some(reason) = refusal(&v) {
                    return finish(json!({"outcome":reason}));
                }
                if v.base.receive_status == 2 {
                    let mut view = detail(&v.base, &v.detail, 0);
                    if v.detail.change_wording.trim().is_empty() {
                        view["changeWording"] = json!(notice(&v.system_message));
                    }
                    view["outcome"] = json!("opened");
                    view["showDetail"] = json!(v.detail.records.is_empty());
                    return finish(view);
                }
            }
            Err(e) if is_session_rejected(&e) => return Err(SessionError::ServiceRequiresApproval),
            Err(e) if e.is::<NativeRequestNotSubmitted>() => {
                return finish(json!({"outcome":"notSubmitted"}))
            }
            _ => {}
        }
        match receive().await {
            Ok(v) if matches(&v.base) => finish(cover(&v, true)),
            Err(e) if is_session_rejected(&e) => Err(SessionError::ServiceRequiresApproval),
            _ => finish(json!({"outcome":"unknown"})),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn red_packet_notices_are_display_only() {
        assert_eq!(
            notice(" <_wc_custom_link_ href='wxpay://private'>Mei</_wc_custom_link_> credited ")
                .as_deref(),
            Some("Mei credited")
        );
        for invalid in ["", "<bad", "https://private", "x\0y"] {
            assert!(notice(invalid).is_none());
        }
        let mut r = rp::RedPacketReceiveReply::default();
        r.extra_message = " note ".into();
        r.base.sender_username = "sender".into();
        let view = cover(&r, false);
        assert_eq!(view["extraMessage"], "note");
        assert_eq!(view["senderID"], "sender");
    }

    #[test]
    fn red_packet_eligibility_and_lost_receipt() {
        let mut r = rp::RedPacketReceiveReply::default();
        r.base.hb_status = 3;
        r.timing_identifier = "private".into();
        assert_eq!(cover(&r, false)["outcome"], "available");
        assert!(!cover(&r, false).to_string().contains("private"));
        assert_eq!(cover(&r, true)["outcome"], "unknown");
        r.base.receive_status = 1;
        assert_eq!(cover(&r, false)["outcome"], "unavailable");
        r.base.receive_status = 2;
        assert_eq!(cover(&r, true)["outcome"], "opened");
        r.base.result.retcode = 1;
        assert_eq!(cover(&r, true), json!({"outcome":"unknown"}));
        assert!(serde_json::from_value::<RedPacketCommand>(
            json!({"kind":"open","timing_identifier":"cached"})
        )
        .is_err());
    }
    #[test]
    fn red_packet_receipt_access_is_independent_of_open_and_auto_display() {
        let mut r = rp::RedPacketReceiveReply::default();
        r.base.hb_status = 3;
        r.base.hb_type = 1;
        r.timing_identifier = "fresh".into();
        let view = cover(&r, false);
        assert_eq!(view["outcome"], "available");
        assert_eq!(view["canViewDetail"], true);
        assert_eq!(view["showDetail"], false);
        r.base.hb_type = 3;
        r.base.hb_status = 4;
        assert_eq!(cover(&r, false)["canViewDetail"], true);
        r.base.hb_status = 6;
        assert_eq!(cover(&r, false)["canViewDetail"], false);
        assert_eq!(cover(&r, false)["showDetail"], false);
        r.base.hb_type = 0;
        r.base.is_sender = true;
        assert_eq!(cover(&r, false)["showDetail"], true);
        assert_eq!(cover(&r, false)["canViewDetail"], true);
        assert!(cover(&r, true)["outcome"] != "available");
    }

    #[test]
    fn red_packet_detail_cursor_and_refusal() {
        let mut r = rp::RedPacketOpenReply::default();
        r.intercept = Some(rp::RedPacketIntercept {
            win_type: 1,
            ..Default::default()
        });
        assert_eq!(refusal(&r), Some("intercepted"));
        r.detail.received_count = 5;
        r.detail.head_title = " 2 of 5 ".into();
        r.detail.change_wording = " credited ".into();
        r.detail.records.push(rp::RedPacketClaimRecord {
            receive_time: "123".into(),
            game_tips: " best ".into(),
            username: " fixture ".into(),
            ..Default::default()
        });
        let page = detail(&r.base, &r.detail, 2);
        assert_eq!(page["headTitle"], "2 of 5");
        assert_eq!(page["changeWording"], "credited");
        assert_eq!(page["records"][0]["gameTips"], "best");
        assert_eq!(page["records"][0]["username"], "fixture");
        assert_eq!(
            detail(&r.base, &r.detail, 2)["page"],
            json!({"offset":3,"beforeTimestamp":"123"})
        );
        assert!(detail(&r.base, &r.detail, 4)["page"].is_null());
        r.detail.records[0].receive_time.clear();
        assert!(detail(&r.base, &r.detail, 0)["page"].is_null());
    }
}
