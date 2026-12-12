//! Pure-Rust `.wxapkg` decryption (`V1MMWX` AES-256-CBC + PBKDF2-HMAC-SHA1 + XOR).

use aes::cipher::{block_padding::Pkcs7, BlockDecryptMut, KeyIvInit};
use anyhow::{anyhow, ensure, Result};

type Aes256CbcDec = cbc::Decryptor<aes::Aes256>;

pub const V1MMWX_MAGIC: &[u8; 6] = b"V1MMWX";
const PBKDF2_SALT: &[u8] = b"saltiest";
const PBKDF2_ITERATIONS: u32 = 1000;
const AES_IV: &[u8; 16] = b"the iv: 16 bytes";
const ENCRYPTED_HEAD_LEN: usize = 1024;
const DEFAULT_XOR_BYTE: u8 = 0x66;

/// Minimal RFC 3174 SHA-1 implementation in pure Rust (avoids adding `sha1` to Cargo.lock).
pub fn sha1_digest(data: &[u8]) -> [u8; 20] {
    let mut h: [u32; 5] = [0x67452301, 0xEFCDAB89, 0x98BADCFE, 0x10325476, 0xC3D2E1F0];
    let bit_len = (data.len() as u64).wrapping_mul(8);
    let mut padded = Vec::with_capacity(data.len() + 72);
    padded.extend_from_slice(data);
    padded.push(0x80);
    while padded.len() % 64 != 56 {
        padded.push(0);
    }
    padded.extend_from_slice(&bit_len.to_be_bytes());

    for chunk in padded.chunks_exact(64) {
        let mut w = [0u32; 80];
        for i in 0..16 {
            w[i] = u32::from_be_bytes([
                chunk[i * 4],
                chunk[i * 4 + 1],
                chunk[i * 4 + 2],
                chunk[i * 4 + 3],
            ]);
        }
        for i in 16..80 {
            w[i] = (w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16]).rotate_left(1);
        }

        let [mut a, mut b, mut c, mut d, mut e] = h;
        for (i, &wi) in w.iter().enumerate() {
            let (f, k) = match i {
                0..=19 => ((b & c) | ((!b) & d), 0x5A827999u32),
                20..=39 => (b ^ c ^ d, 0x6ED9EBA1u32),
                40..=59 => ((b & c) | (b & d) | (c & d), 0x8F1BBCDCu32),
                _ => (b ^ c ^ d, 0xCA62C1D6u32),
            };
            let temp = a
                .rotate_left(5)
                .wrapping_add(f)
                .wrapping_add(e)
                .wrapping_add(k)
                .wrapping_add(wi);
            e = d;
            d = c;
            c = b.rotate_left(30);
            b = a;
            a = temp;
        }
        h[0] = h[0].wrapping_add(a);
        h[1] = h[1].wrapping_add(b);
        h[2] = h[2].wrapping_add(c);
        h[3] = h[3].wrapping_add(d);
        h[4] = h[4].wrapping_add(e);
    }

    let mut out = [0u8; 20];
    for (i, word) in h.iter().enumerate() {
        out[i * 4..i * 4 + 4].copy_from_slice(&word.to_be_bytes());
    }
    out
}

pub fn hmac_sha1(key: &[u8], data: &[u8]) -> [u8; 20] {
    let mut k = [0u8; 64];
    if key.len() > 64 {
        let digest = sha1_digest(key);
        k[..20].copy_from_slice(&digest);
    } else {
        k[..key.len()].copy_from_slice(key);
    }

    let mut ipad = Vec::with_capacity(64 + data.len());
    let mut opad = Vec::with_capacity(64 + 20);
    for &b in &k {
        ipad.push(b ^ 0x36);
        opad.push(b ^ 0x5c);
    }
    ipad.extend_from_slice(data);
    let inner = sha1_digest(&ipad);
    opad.extend_from_slice(&inner);
    sha1_digest(&opad)
}

pub fn pbkdf2_hmac_sha1(password: &[u8], salt: &[u8], iterations: u32, out: &mut [u8]) {
    let mut block_index: u32 = 1;
    let mut offset = 0usize;
    while offset < out.len() {
        let mut salt_block = Vec::with_capacity(salt.len() + 4);
        salt_block.extend_from_slice(salt);
        salt_block.extend_from_slice(&block_index.to_be_bytes());

        let mut u = hmac_sha1(password, &salt_block);
        let mut t = u;
        for _ in 1..iterations {
            u = hmac_sha1(password, &u);
            for (dst, src) in t.iter_mut().zip(u.iter()) {
                *dst ^= *src;
            }
        }
        let take = (out.len() - offset).min(20);
        out[offset..offset + take].copy_from_slice(&t[..take]);
        offset += take;
        block_index += 1;
    }
}

/// Decrypt a `.wxapkg` buffer if it carries the `V1MMWX` PC/macOS envelope,
/// or return plaintext `.wxapkg` bytes unchanged if it already starts with `0xBE`.
pub fn decrypt_wxapkg_if_needed(raw: &[u8], app_id: &str) -> Result<Vec<u8>> {
    if raw.first() == Some(&0xBE) {
        return Ok(raw.to_vec());
    }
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
    pbkdf2_hmac_sha1(app_id.as_bytes(), PBKDF2_SALT, PBKDF2_ITERATIONS, &mut key);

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
