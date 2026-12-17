//! Normal-domain CDN routing decoder for Moments media transfers.

use anyhow::{bail, ensure, Result};
use std::collections::BTreeSet;
use std::net::Ipv4Addr;
use wechat_protocol::media::{decode_cdn_config, CdnConfig, CdnLocation};
use wechat_protocol::{protobuf as p, AccountState};

const MAX_BOOTSTRAP_BYTES: usize = 512 * 1024;
const MAX_RULE_BYTES: usize = 256 * 1024;
const MAX_RULES: usize = 512;
const MAX_CONFIGS: usize = 64;

/// Normal-domain CDN routing selector for Moments media transfers (`GetCDNDnsResponse` field 5).
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct SnsNormalCdnRoute {
    pub app_protocol: u32,
    pub scene: u32,
    pub file_type: u32,
    pub operation: u32,
}

impl SnsNormalCdnRoute {
    pub const fn ordinary_image_upload(scene: u32, file_type: u32) -> Self {
        Self {
            app_protocol: 3,
            scene,
            file_type,
            operation: 1,
        }
    }

    pub const fn ordinary_video_upload(scene: u32, file_type: u32) -> Self {
        Self {
            app_protocol: 3,
            scene,
            file_type,
            operation: 1,
        }
    }
}

fn number(fields: &[p::Field], tag: u32) -> Result<u32> {
    wire_u32(p::scalar(fields, tag)?)
}

fn optional_number(fields: &[p::Field], tag: u32) -> Result<u32> {
    match p::optional(fields, tag)? {
        Some(p::Value::Varint(value)) => wire_u32(*value),
        Some(_) => bail!("Invalid CDN field type"),
        None => Ok(0),
    }
}

fn wire_u32(value: u64) -> Result<u32> {
    let low = value as u32;
    ensure!(
        value == u64::from(low) || value == (low as i32 as i64 as u64),
        "Invalid 32-bit CDN number"
    );
    Ok(low)
}

fn repeated(fields: &[p::Field], tag: u32, limit: usize) -> Result<Vec<&[u8]>> {
    let mut out = Vec::new();
    for field in fields.iter().filter(|f| f.number == tag) {
        let p::Value::Bytes(bytes) = &field.value else {
            bail!("Invalid repeated CDN field");
        };
        out.push(bytes.as_slice());
        ensure!(out.len() <= limit, "CDN list exceeds limit");
    }
    Ok(out)
}

fn repeated_varints(fields: &[p::Field], tag: u32, limit: usize) -> Result<Vec<u64>> {
    let mut out = Vec::new();
    for field in fields.iter().filter(|f| f.number == tag) {
        let p::Value::Varint(value) = field.value else {
            bail!("Invalid repeated CDN varint");
        };
        out.push(value);
        ensure!(out.len() <= limit, "CDN varint list exceeds limit");
    }
    Ok(out)
}

fn repeated_ints(fields: &[p::Field], tag: u32, limit: usize) -> Result<Vec<u64>> {
    let mut out = Vec::new();
    for field in fields.iter().filter(|f| f.number == tag) {
        match &field.value {
            p::Value::Varint(value) => out.push(*value),
            p::Value::Bytes(packed) => {
                let mut offset = 0;
                while offset < packed.len() {
                    out.push(p::read_varint(packed, &mut offset)?);
                }
            }
            _ => bail!("Invalid repeated CDN varint"),
        }
        ensure!(out.len() <= limit, "CDN varint list exceeds limit");
    }
    Ok(out)
}

fn decode_rule_table_config(
    response: &[p::Field],
    normal: &CdnConfig,
    account: &AccountState,
    route: SnsNormalCdnRoute,
    require_port_443: bool,
) -> Result<Option<CdnConfig>> {
    let Some(field5) = p::optional(response, 5)? else {
        return Ok(None);
    };
    let p::Value::Bytes(raw_buf) = field5 else {
        bail!("Invalid CDN rule table field");
    };
    let raw = p::unbuffer(raw_buf)?;
    ensure!(
        !raw.is_empty() && raw.len() <= MAX_RULE_BYTES,
        "Normal CDN routing table size invalid"
    );
    let table = p::decode(&raw)?;
    ensure!(
        number(&table, 1)? == normal.version && u64::from(number(&table, 2)?) == normal.uin,
        "Normal CDN routing identity mismatch"
    );
    let location = CdnLocation {
        province: optional_number(&table, 3)?,
        city: optional_number(&table, 4)?,
        isp: optional_number(&table, 5)?,
    };

    let mut selected: Option<(i32, u32, bool)> = None;
    for raw_rule in repeated(&table, 8, MAX_RULES)? {
        let rule = p::decode(raw_rule)?;
        ensure!(
            rule.iter().all(|f| (1..=6).contains(&f.number)),
            "Unsupported CDN routing predicate"
        );
        let sequence = number(&rule, 1)? as i32;
        let predicates = [
            (number(&rule, 2)?, route.app_protocol),
            (number(&rule, 3)?, route.scene),
            (number(&rule, 4)?, route.file_type),
            (number(&rule, 5)?, route.operation),
        ];
        let proid = number(&rule, 6)?;
        ensure!(proid != 0, "Invalid CDN routing target");
        if !predicates
            .iter()
            .all(|(predicate, actual)| *predicate == 0 || predicate == actual)
        {
            continue;
        }
        match selected {
            Some((priority, previous, _)) if priority == sequence => {
                selected = Some((priority, previous, true));
            }
            Some((priority, _, _)) if priority < sequence => {}
            _ => selected = Some((sequence, proid, false)),
        }
    }
    let Some((_, proid, ambiguous)) = selected else {
        return Ok(None);
    };
    ensure!(!ambiguous, "Ambiguous CDN routing priority");

    let mut config_ids = BTreeSet::new();
    let mut selected_config = None;
    for raw_config in repeated(&table, 7, MAX_CONFIGS)? {
        let config = p::decode(raw_config)?;
        let id = number(&config, 1)?;
        ensure!(id != 0 && config_ids.insert(id), "Ambiguous CDN config ID");
        if id != proid {
            continue;
        }
        let auth_key = p::data(&config, 8)?.to_vec();
        let front_id = number(&config, 2)?;
        ensure!(front_id != 0, "Missing CDN front ID");
        let mut server_ips = Vec::new();
        for value in repeated_varints(&config, 3, 32)? {
            let ip = Ipv4Addr::from(wire_u32(value)?.to_le_bytes());
            ensure!(
                wechat_ext_compat::media_ext::is_public_ip(ip.into()),
                "CDN endpoint is not public IPv4"
            );
            ensure!(!server_ips.contains(&ip), "Duplicate CDN endpoint");
            server_ips.push(ip);
        }
        let ports = repeated_ints(&config, 7, 16)?;
        let mut has_port_443 = ports.is_empty();
        for value in ports {
            ensure!((1..=65535).contains(&value), "Invalid CDN port");
            has_port_443 |= value == 443;
        }
        if require_port_443 {
            ensure!(has_port_443, "CDN route does not advertise port 443");
        }
        let result = CdnConfig {
            version: normal.version,
            uin: normal.uin,
            client_version: account.device.client_version as u32,
            client_os_type: account.device.device_type.clone(),
            auth_key,
            server_ips,
            front_id,
            location: Some(location),
        };
        result.validate()?;
        selected_config = Some(result);
    }
    match selected_config {
        Some(cfg) => Ok(Some(cfg)),
        None => bail!("CDN routing target is missing"),
    }
}

fn decode_cdn_group_config(
    response: &[p::Field],
    account: &AccountState,
    field_number: u32,
) -> Result<Option<CdnConfig>> {
    let Some(field) = p::optional(response, field_number)? else {
        return Ok(None);
    };
    let p::Value::Bytes(raw) = field else {
        bail!("Invalid CDN group field");
    };
    let group = p::decode(raw)?;
    let version = number(&group, 1)?;
    let uin = p::scalar(&group, 2)?;
    ensure!(uin == account.uin as u64, "CDN account identity mismatch");
    let auth_key = p::unbuffer(p::data(&group, 8)?)?;
    let mut server_ips = Vec::new();
    for raw_ip in repeated(&group, 6, 32)? {
        let ip_fields = p::decode(raw_ip)?;
        let ip_str = std::str::from_utf8(p::data(&ip_fields, 1)?)?;
        let ip: Ipv4Addr = ip_str.parse()?;
        ensure!(
            wechat_ext_compat::media_ext::is_public_ip(ip.into()),
            "CDN endpoint is not public IPv4"
        );
        if !server_ips.contains(&ip) {
            server_ips.push(ip);
        }
    }
    let result = CdnConfig {
        version,
        uin,
        client_version: account.device.client_version as u32,
        client_os_type: account.device.device_type.clone(),
        auth_key,
        server_ips,
        front_id: 0,
        location: None,
    };
    result.validate()?;
    Ok(Some(result))
}

/// Decode one normal-domain Moments route from `GetCDNDnsResponse` field 5 (`CDNDnsRoute`),
/// bound to the authenticated account's normal CDN group (field 2).
pub fn decode_sns_normal_cdn_config(
    input: &[u8],
    account: &AccountState,
    route: SnsNormalCdnRoute,
) -> Result<CdnConfig> {
    ensure!(
        input.len() <= MAX_BOOTSTRAP_BYTES,
        "CDN bootstrap too large"
    );
    let normal = decode_cdn_config(input, account)?;
    let response = p::decode(input)?;
    decode_rule_table_config(&response, &normal, account, route, true)?
        .ok_or_else(|| anyhow::anyhow!("No normal SNS CDN route"))
}

/// Decode a Moments download route from `GetCDNDnsResponse` field 5 (`CDNDnsRoute`),
/// falling back to `AppDnsInfo` (field 4) then `SnsDnsInfo` (field 3) when no rule
/// matches, matching `wechat_protocol::moments::decode_sns_cdn_routes`.
pub fn decode_sns_download_cdn_config(
    input: &[u8],
    account: &AccountState,
    route: SnsNormalCdnRoute,
) -> Result<CdnConfig> {
    ensure!(
        input.len() <= MAX_BOOTSTRAP_BYTES,
        "CDN bootstrap too large"
    );
    let normal = decode_cdn_config(input, account)?;
    let response = p::decode(input)?;
    if let Some(cfg) = decode_rule_table_config(&response, &normal, account, route, false)? {
        return Ok(cfg);
    }
    if let Ok(Some(app)) = decode_cdn_group_config(&response, account, 4) {
        return Ok(app);
    }
    decode_cdn_group_config(&response, account, 3)?
        .ok_or_else(|| anyhow::anyhow!("No normal SNS CDN route"))
}
