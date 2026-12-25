//! Legacy `.wxapkg` decryption (`V1MMWX` AES-256-CBC + PBKDF2-HMAC-SHA1 + XOR).

use aes::cipher::{block_padding::Pkcs7, BlockDecryptMut, KeyIvInit};
use anyhow::{anyhow, ensure, Result};

type Aes256CbcDec = cbc::Decryptor<aes::Aes256>;

pub const V1MMWX_MAGIC: &[u8; 6] = b"V1MMWX";
const PBKDF2_SALT: &[u8] = b"saltiest";
const PBKDF2_ITERATIONS: u32 = 1000;
const AES_IV: &[u8; 16] = b"the iv: 16 bytes";
const ENCRYPTED_HEAD_LEN: usize = 1024;
const DEFAULT_XOR_BYTE: u8 = 0x66;

/// This legacy package format fixes the KDF and digest. Use the provider
/// already locked for the upstream TLS stack rather than local SHA-1/HMAC.
pub fn pbkdf2_hmac_sha1(
    password: &[u8],
    salt: &[u8],
    iterations: u32,
    out: &mut [u8],
) -> Result<()> {
    let rounds = std::num::NonZeroU32::new(iterations)
        .ok_or_else(|| anyhow!("invalid PBKDF2 iteration count"))?;
    ring::pbkdf2::derive(ring::pbkdf2::PBKDF2_HMAC_SHA1, rounds, salt, password, out);
    Ok(())
}

/// The in-memory download and on-disk package must verify the same bytes.
pub(crate) fn package_digest_matches(bytes: &[u8], expected: Option<&str>) -> bool {
    expected.filter(|s| !s.is_empty()).is_none_or(|id| {
        hex::encode(wechat_protocol::crypto::md5(bytes)).eq_ignore_ascii_case(id.trim())
    })
}

/// Decrypt a `.wxapkg` buffer if it carries the `V1MMWX` PC/macOS envelope,
/// or return plaintext `.wxapkg` bytes unchanged if it already starts with `0xBE`.
pub fn decrypt_wxapkg_if_needed(raw: &[u8], app_id: &str) -> Result<Vec<u8>> {
    if raw.first() == Some(&0xBE) {
        ensure!(
            raw.len() <= crate::wxapkg::MAX_PACKAGE_BYTES,
            ".wxapkg exceeds size limit"
        );
        return Ok(raw.to_vec());
    }
    ensure!(
        raw.len() <= crate::wxapkg::MAX_PACKAGE_BYTES + V1MMWX_MAGIC.len() + 16,
        ".wxapkg exceeds size limit"
    );
    ensure!(
        !raw.starts_with(b"\x28\xB5\x2F\xFD"),
        "Zstd-compressed .wxapkg payload requires uncompressed fallback URL"
    );
    ensure!(
        raw.starts_with(V1MMWX_MAGIC),
        "Unrecognized .wxapkg header (expected 0xBE or V1MMWX)"
    );
    ensure!(
        !app_id.is_empty(),
        "AppID is required to decrypt V1MMWX .wxapkg"
    );
    let payload = &raw[V1MMWX_MAGIC.len()..];
    ensure!(
        payload.len() >= ENCRYPTED_HEAD_LEN,
        "Truncated V1MMWX .wxapkg payload"
    );

    let mut key = [0u8; 32];
    pbkdf2_hmac_sha1(app_id.as_bytes(), PBKDF2_SALT, PBKDF2_ITERATIONS, &mut key)?;

    let mut head_buf = payload[..ENCRYPTED_HEAD_LEN].to_vec();
    let dec = Aes256CbcDec::new_from_slices(&key, AES_IV)
        .map_err(|e| anyhow!("AES-256-CBC init failed: {e}"))?;
    let mut head_nopad = head_buf.clone();
    let head_plain: &[u8] = if let Ok(unpadded) = dec.decrypt_padded_mut::<Pkcs7>(&mut head_buf) {
        unpadded
    } else {
        let dec2 = Aes256CbcDec::new_from_slices(&key, AES_IV)
            .map_err(|e| anyhow!("AES-256-CBC init failed: {e}"))?;
        dec2.decrypt_padded_mut::<aes::cipher::block_padding::NoPadding>(&mut head_nopad)
            .map_err(|_| anyhow!("V1MMWX AES-256-CBC decryption failed"))?
    };

    let xor_key = if app_id.len() >= 2 {
        app_id.as_bytes()[app_id.len() - 2]
    } else {
        DEFAULT_XOR_BYTE
    };

    let mut out = Vec::with_capacity(head_plain.len() + payload.len() - ENCRYPTED_HEAD_LEN);
    out.extend_from_slice(head_plain);
    out.extend(payload[ENCRYPTED_HEAD_LEN..].iter().map(|b| b ^ xor_key));

    ensure!(
        out.first() == Some(&0xBE),
        "Decrypted .wxapkg does not start with 0xBE magic"
    );
    Ok(out)
}
