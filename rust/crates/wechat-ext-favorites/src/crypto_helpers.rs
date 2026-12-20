//! Local pure-Rust crypto helpers for Favorites (avoiding private
//! `wechat-protocol` internals).

use aes::cipher::{BlockDecrypt, KeyInit};
use anyhow::{bail, ensure, Result};
use md5::{Digest, Md5};
use subtle::ConstantTimeEq;

pub use wechat_ext_moments::crypto_helpers::{
    aes_128_ecb_encrypt, aes_128_ecb_encrypt_no_pad, sha256_array,
};

pub fn md5_array(input: &[u8]) -> [u8; 16] {
    wechat_protocol::crypto::md5(input)
        .try_into()
        .expect("MD5 digest length")
}

pub fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    a.len() == b.len() && bool::from(a.ct_eq(b))
}

pub use wechat_protocol::crypto::random;

// The upstream streaming digest and decryptor are crate-private.
pub struct Md5Hasher(Md5);

impl Md5Hasher {
    pub fn new() -> Result<Self> {
        Ok(Self(Md5::new()))
    }

    pub fn update(&mut self, bytes: &[u8]) -> Result<()> {
        self.0.update(bytes);
        Ok(())
    }

    pub fn finish(&mut self) -> Result<[u8; 16]> {
        Ok(self.0.clone().finalize().into())
    }
}

pub struct Aes128EcbDecryptor {
    cipher: aes::Aes128,
    pending: Vec<u8>,
    last_plain: Option<[u8; 16]>,
}

impl Aes128EcbDecryptor {
    pub fn new(key: &[u8; 16]) -> Result<Self> {
        let cipher =
            aes::Aes128::new_from_slice(key).map_err(|_| anyhow::anyhow!("invalid_aes_ecb_key"))?;
        Ok(Self {
            cipher,
            pending: Vec::with_capacity(32),
            last_plain: None,
        })
    }

    pub fn update(&mut self, input: &[u8], output: &mut [u8]) -> Result<usize> {
        self.pending.extend_from_slice(input);
        let mut written = 0usize;
        while self.pending.len() >= 16 {
            if let Some(prev) = self.last_plain.take() {
                ensure!(output.len() >= written + 16, "decrypt_output_too_small");
                output[written..written + 16].copy_from_slice(&prev);
                written += 16;
            }
            let mut block = [0u8; 16];
            block.copy_from_slice(&self.pending[..16]);
            self.pending.drain(..16);
            self.cipher
                .decrypt_block(aes::Block::from_mut_slice(&mut block));
            self.last_plain = Some(block);
        }
        Ok(written)
    }

    pub fn finalize(&mut self, output: &mut [u8]) -> Result<usize> {
        ensure!(self.pending.is_empty(), "incomplete_ecb_block");
        let Some(last) = self.last_plain.take() else {
            bail!("empty_ecb_stream");
        };
        let pad = last[15] as usize;
        ensure!((1..=16).contains(&pad), "invalid_pkcs7_padding");
        ensure!(
            last[16 - pad..].iter().all(|&b| b as usize == pad),
            "invalid_pkcs7_padding"
        );
        let len = 16 - pad;
        ensure!(output.len() >= len, "decrypt_output_too_small");
        output[..len].copy_from_slice(&last[..len]);
        Ok(len)
    }
}
