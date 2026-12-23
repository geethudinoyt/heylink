use anyhow::{anyhow, Result};
use base64::{engine::general_purpose::STANDARD as B64, Engine};
use hkdf::Hkdf;
use hmac::{Hmac, Mac};
use p256::{
    ecdh::diffie_hellman, elliptic_curve::sec1::ToEncodedPoint, PublicKey, SecretKey,
};
use rand::rngs::OsRng;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

use crate::config;
use crate::util;

type HmacSha256 = Hmac<Sha256>;

#[derive(Serialize, Deserialize)]
struct IdentityFile {
    id: String,
    name: String,
    secret_hex: String,
    public_b64: String,
    created_at: u64,
}

pub struct Identity {
    pub secret: SecretKey,
    pub public: PublicKey,
    pub public_b64: String,
    pub id: String,
    pub name: String,
}

impl Identity {
    /// Creates an in-memory identity without touching disk.
    pub fn generate(name: &str) -> Result<Self> {
        let secret = SecretKey::random(&mut OsRng);
        let public = secret.public_key();
        let public_b64 = B64.encode(public.to_encoded_point(false).as_bytes());
        let id = device_id_from_public(&public_b64);
        Ok(Self {
            secret,
            public,
            public_b64,
            id,
            name: name.to_string(),
        })
    }

    pub fn load_or_create() -> Result<Self> {
        config::ensure_home()?;
        let path = config::identity_path();
        if path.exists() {
            let file: IdentityFile = serde_json::from_slice(&std::fs::read(&path)?)?;
            let raw = hex::decode(&file.secret_hex)?;
            if raw.len() != 32 {
                return Err(anyhow!("identity key has wrong length"));
            }
            let mut field = p256::FieldBytes::default();
            field.copy_from_slice(&raw);
            let secret = SecretKey::from_bytes(&field)?;
            let public = secret.public_key();
            let public_b64 = B64.encode(public.to_encoded_point(false).as_bytes());
            let id = device_id_from_public(&public_b64);
            Ok(Self {
                secret,
                public,
                public_b64,
                id,
                name: file.name,
            })
        } else {
            let secret = SecretKey::random(&mut OsRng);
            let public = secret.public_key();
            let public_b64 = B64.encode(public.to_encoded_point(false).as_bytes());
            let id = device_id_from_public(&public_b64);
            let name = util::hostname();
            let file = IdentityFile {
                id: id.clone(),
                name: name.clone(),
                secret_hex: hex::encode(secret.to_bytes()),
                public_b64: public_b64.clone(),
                created_at: util::now(),
            };
            config::save_json(&path, &file)?;
            Ok(Self {
                secret,
                public,
                public_b64,
                id,
                name,
            })
        }
    }
}

pub fn fingerprint(public_b64: &str) -> Result<String> {
    let bytes = B64.decode(public_b64)?;
    Ok(hex::encode(Sha256::digest(bytes)))
}

pub fn device_id_from_public(public_b64: &str) -> String {
    let bytes = B64.decode(public_b64).unwrap_or_default();
    let digest = Sha256::digest(&bytes);
    hex::encode(&digest[..8])
}

pub fn shared_secret(own: &SecretKey, peer_public_b64: &str) -> Result<Vec<u8>> {
    let peer_bytes = B64.decode(peer_public_b64)?;
    let peer = PublicKey::from_sec1_bytes(&peer_bytes)?;
    let shared = diffie_hellman(own.to_nonzero_scalar(), peer.as_affine());
    Ok(shared.raw_secret_bytes().to_vec())
}

pub fn random_bytes(n: usize) -> Vec<u8> {
    use rand::RngCore;
    let mut buf = vec![0u8; n];
    OsRng.fill_bytes(&mut buf);
    buf
}

pub fn b64(bytes: &[u8]) -> String {
    B64.encode(bytes)
}

pub fn b64_decode(text: &str) -> Result<Vec<u8>> {
    Ok(B64.decode(text)?)
}

pub struct SessionKeys {
    pub pair_key: [u8; 32],
    pub session_key: [u8; 64],
    pub pin: String,
}

impl SessionKeys {
    pub fn initiator_to_responder(&self) -> &[u8] {
        &self.session_key[..32]
    }

    pub fn responder_to_initiator(&self) -> &[u8] {
        &self.session_key[32..]
    }
}

pub fn derive_keys(
    shared: &[u8],
    initiator_nonce: &[u8],
    responder_nonce: &[u8],
) -> Result<SessionKeys> {
    let mut salt = Vec::with_capacity(initiator_nonce.len() + responder_nonce.len());
    salt.extend_from_slice(initiator_nonce);
    salt.extend_from_slice(responder_nonce);

    let hk = Hkdf::<Sha256>::new(Some(&salt), shared);
    let mut pair_key = [0u8; 32];
    hk.expand(b"heylink/1/pair", &mut pair_key)
        .map_err(|_| anyhow!("hkdf expand failed"))?;
    let mut session_key = [0u8; 64];
    hk.expand(b"heylink/1/session", &mut session_key)
        .map_err(|_| anyhow!("hkdf expand failed"))?;

    let tag = hmac_bytes(&pair_key, b"heylink/1/pin")?;
    let number = u32::from_be_bytes([tag[0], tag[1], tag[2], tag[3]]) % 1_000_000;

    Ok(SessionKeys {
        pair_key,
        session_key,
        pin: format!("{number:06}"),
    })
}

pub fn hmac_bytes(key: &[u8], message: &[u8]) -> Result<Vec<u8>> {
    let mut mac = HmacSha256::new_from_slice(key)?;
    mac.update(message);
    Ok(mac.finalize().into_bytes().to_vec())
}

pub fn hmac_b64(key: &[u8], message: &[u8]) -> Result<String> {
    Ok(B64.encode(hmac_bytes(key, message)?))
}

pub fn verify_hmac_b64(key: &[u8], message: &[u8], proof: &str) -> bool {    let Ok(expected) = hmac_bytes(key, message) else {
        return false;
    };
    let Ok(got) = B64.decode(proof) else {
        return false;
    };
    if expected.len() != got.len() {
        return false;
    }
    let mut diff = 0u8;
    for (a, b) in expected.iter().zip(got.iter()) {
        diff |= a ^ b;
    }
    diff == 0
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn derived_keys_are_stable() {
        let first = derive_keys(&[7u8; 32], &[1u8; 32], &[2u8; 32]).unwrap();
        let second = derive_keys(&[7u8; 32], &[1u8; 32], &[2u8; 32]).unwrap();
        assert_eq!(first.session_key, second.session_key);
        assert_eq!(first.pair_key, second.pair_key);
        assert_eq!(first.pin, second.pin);
        assert_eq!(first.pin.len(), 6);
        assert_eq!(
            first.initiator_to_responder(),
            &first.session_key[..32]
        );
        assert_eq!(
            first.responder_to_initiator(),
            &first.session_key[32..]
        );
    }

    #[test]
    fn hmac_detects_tampering() {
        let proof = hmac_b64(b"key", b"message").unwrap();
        assert!(verify_hmac_b64(b"key", b"message", &proof));
        assert!(!verify_hmac_b64(b"key", b"other", &proof));
        assert!(!verify_hmac_b64(b"other", b"message", &proof));
    }
}
