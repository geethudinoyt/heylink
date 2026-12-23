use anyhow::{bail, Context, Result};
use serde_json::{json, Value};

use crate::{
    config::{Peer, PeerStore},
    crypto::{self, Identity, SessionKeys},
    util,
    wire::Connection,
};

#[derive(Clone, Debug)]
pub struct PeerInfo {
    pub id: String,
    pub name: String,
    pub platform: String,
    pub public_b64: String,
    pub caps: Vec<String>,
    pub listen_port: u16,
}

fn platform() -> &'static str {
    match std::env::consts::OS {
        "windows" => "windows",
        "macos" => "macos",
        "linux" => "linux",
        _ => "unknown",
    }
}

fn parse_hello(value: &Value) -> Result<(PeerInfo, Vec<u8>)> {
    if value.get("t").and_then(Value::as_str) != Some("hello") {
        bail!("expected a hello message");
    }
    let version = value.get("v").and_then(Value::as_u64).unwrap_or(0);
    if version != 1 {
        bail!("unsupported protocol version {version}");
    }
    let id = value["id"].as_str().context("hello.id")?.to_string();
    let name = value["name"].as_str().unwrap_or("unknown").to_string();
    let platform = value["platform"].as_str().unwrap_or("unknown").to_string();
    let public_b64 = value["pub"].as_str().context("hello.pub")?.to_string();
    let nonce = crypto::b64_decode(value["nonce"].as_str().context("hello.nonce")?)?;
    if nonce.len() != 32 {
        bail!("invalid nonce length");
    }
    if id != crypto::device_id_from_public(&public_b64) {
        bail!("peer id does not match its public key");
    }
    let caps = value["caps"]
        .as_array()
        .map(|items| {
            items
                .iter()
                .filter_map(|item| item.as_str().map(str::to_string))
                .collect()
        })
        .unwrap_or_default();
    let listen_port = value["listenPort"].as_u64().unwrap_or(0).min(65535) as u16;
    Ok((
        PeerInfo {
            id,
            name,
            platform,
            public_b64,
            caps,
            listen_port,
        },
        nonce,
    ))
}

fn make_peer(info: &PeerInfo, existing: Option<&Peer>) -> Result<Peer> {
    Ok(Peer {
        id: info.id.clone(),
        name: info.name.clone(),
        platform: info.platform.clone(),
        public_b64: info.public_b64.clone(),
        fingerprint: crypto::fingerprint(&info.public_b64)?,
        added_at: existing.map(|p| p.added_at).unwrap_or_else(util::now),
        last_seen: util::now(),
        last_addr: existing.and_then(|p| p.last_addr.clone()),
    })
}

fn send_error(conn: &mut Connection, code: &str, message: &str) {
    let _ = conn.write_json(&json!({"t":"error","code":code,"message":message}));
}

const QR_PROOF_PREFIX: &[u8] = b"heylink/1/qr";

pub fn qr_proof(pair_key: &[u8], token: &str) -> Result<String> {
    let mut message = QR_PROOF_PREFIX.to_vec();
    message.extend_from_slice(token.as_bytes());
    crypto::hmac_b64(pair_key, &message)
}

pub fn verify_qr_proof(pair_key: &[u8], token: &str, proof: &str) -> bool {
    let mut message = QR_PROOF_PREFIX.to_vec();
    message.extend_from_slice(token.as_bytes());
    crypto::verify_hmac_b64(pair_key, &message, proof)
}

fn hello_value(
    identity: &Identity,
    name: &str,
    nonce: &[u8],
    listen_port: u16,
    extra: Value,
) -> Value {
    let mut value = json!({
        "t": "hello",
        "v": 1,
        "id": identity.id,
        "name": name,
        "platform": platform(),
        "caps": ["file", "clipboard", "pair"],
        "pub": identity.public_b64,
        "nonce": crypto::b64(nonce),
        "listenPort": listen_port,
    });
    if let (Some(obj), Some(extra)) = (value.as_object_mut(), extra.as_object()) {
        for (k, v) in extra {
            obj.insert(k.clone(), v.clone());
        }
    }
    value
}

/// Runs the handshake as the TCP client. Returns the responder's info and
/// leaves the connection encrypted.
pub fn handshake_initiator(
    conn: &mut Connection,
    identity: &Identity,
    display_name: &str,
    peers: &PeerStore,
    confirm_pin: &mut dyn FnMut(&str) -> bool,
    qr_token: Option<&str>,
) -> Result<PeerInfo> {
    let initiator_nonce = crypto::random_bytes(32);
    conn.write_json(&hello_value(
        identity,
        display_name,
        &initiator_nonce,
        0,
        json!({}),
    ))?;

    let response = conn.read_json()?;
    if response["t"] == "error" {
        bail!(
            "peer refused connection: {}",
            response["message"].as_str().unwrap_or("error")
        );
    }
    let (peer, responder_nonce) = parse_hello(&response)?;

    if let Some(stored) = peers.find_by_id(&peer.id) {
        if stored.public_b64 != peer.public_b64 {
            send_error(
                conn,
                "identity-changed",
                "stored key for this device is different",
            );
            bail!(
                "identity of {} changed; forget the old peer before pairing again",
                peer.name
            );
        }
    }

    let shared = crypto::shared_secret(&identity.secret, &peer.public_b64)?;
    let keys = crypto::derive_keys(&shared, &initiator_nonce, &responder_nonce)?;
    let trusted_locally = peers.find_by_id(&peer.id).is_some();

    if !trusted_locally {
        if !response["pairingOpen"].as_bool().unwrap_or(false) {
            send_error(conn, "not-paired", "the other device is not accepting pairing");
            bail!("the other device is not accepting pairing right now");
        }
        if let Some(token) = qr_token {
            // The QR code was the human consent: prove we know its one-time token.
            conn.write_json(&json!({
                "t": "pair",
                "proof": crypto::hmac_b64(&keys.pair_key, b"heylink/1/pair-request")?,
                "qr": qr_proof(&keys.pair_key, token)?,
            }))?;
        } else {
            if !confirm_pin(&keys.pin) {
                send_error(conn, "pair-declined", "pairing was declined");
                bail!("pairing declined");
            }
            conn.write_json(&json!({
                "t": "pair",
                "proof": crypto::hmac_b64(&keys.pair_key, b"heylink/1/pair-request")?,
            }))?;
        }
        let reply = conn.read_json()?;
        if reply["t"] == "error" {
            bail!(
                "pairing failed: {}",
                reply["message"].as_str().unwrap_or("error")
            );
        }
        if reply["t"] != "pair-ok"
            || !crypto::verify_hmac_b64(
                &keys.pair_key,
                b"heylink/1/pair-ack",
                reply["proof"].as_str().unwrap_or(""),
            )
        {
            bail!("pairing confirmation failed");
        }
    }

    authenticate_initiator(conn, &keys)?;
    conn.enable_encryption(keys.responder_to_initiator(), keys.initiator_to_responder())?;
    Ok(peer)
}

fn authenticate_initiator(conn: &mut Connection, keys: &SessionKeys) -> Result<()> {
    conn.write_json(&json!({
        "t": "auth",
        "proof": crypto::hmac_b64(&keys.session_key, b"heylink/1/auth-initiator")?,
    }))?;
    let reply = conn.read_json()?;
    if reply["t"] == "error" {
        bail!(
            "authentication failed: {}",
            reply["message"].as_str().unwrap_or("error")
        );
    }
    if reply["t"] != "auth-ok"
        || !crypto::verify_hmac_b64(
            &keys.session_key,
            b"heylink/1/auth-responder",
            reply["proof"].as_str().unwrap_or(""),
        )
    {
        bail!("peer authentication failed");
    }
    Ok(())
}

/// Runs the handshake as the TCP server. Returns the initiator's info and
/// leaves the connection encrypted.
pub fn handshake_responder(
    conn: &mut Connection,
    identity: &Identity,
    display_name: &str,
    peers: &mut PeerStore,
    pairing_open: bool,
    confirm_pin: &mut dyn FnMut(&str) -> bool,
    qr_token: Option<&str>,
) -> Result<PeerInfo> {
    let hello = conn.read_json()?;
    if hello["t"] == "error" {
        bail!(
            "peer error: {}",
            hello["message"].as_str().unwrap_or("error")
        );
    }
    let (peer, initiator_nonce) = parse_hello(&hello)?;

    let known = peers.find_by_id(&peer.id).cloned();
    if let Some(stored) = &known {
        if stored.public_b64 != peer.public_b64 {
            send_error(
                conn,
                "identity-changed",
                "stored key for this device is different",
            );
            bail!("identity changed for {}", peer.name);
        }
    }

    let responder_nonce = crypto::random_bytes(32);
    conn.write_json(&hello_value(
        identity,
        display_name,
        &responder_nonce,
        0,
        json!({"paired": known.is_some(), "pairingOpen": pairing_open}),
    ))?;

    let shared = crypto::shared_secret(&identity.secret, &peer.public_b64)?;
    let keys = crypto::derive_keys(&shared, &initiator_nonce, &responder_nonce)?;

    let first = conn.read_json()?;
    match first["t"].as_str().unwrap_or("") {
        "pair" => {
            if !pairing_open {
                send_error(conn, "not-paired", "pairing is not open");
                bail!("pairing is not open");
            }
            if !crypto::verify_hmac_b64(
                &keys.pair_key,
                b"heylink/1/pair-request",
                first["proof"].as_str().unwrap_or(""),
            ) {
                send_error(conn, "auth-failed", "bad pairing proof");
                bail!("bad pairing proof");
            }
            let auto_confirmed = match qr_token {
                Some(token) => {
                    if !verify_qr_proof(
                        &keys.pair_key,
                        token,
                        first["qr"].as_str().unwrap_or(""),
                    ) {
                        send_error(conn, "auth-failed", "bad QR pairing proof");
                        bail!("bad QR pairing proof");
                    }
                    true
                }
                None => false,
            };
            if !auto_confirmed && !confirm_pin(&keys.pin) {
                send_error(conn, "pair-declined", "pairing was declined");
                bail!("pairing declined");
            }
            let stored = make_peer(&peer, known.as_ref())?;
            peers.upsert(stored);
            conn.write_json(&json!({
                "t": "pair-ok",
                "proof": crypto::hmac_b64(&keys.pair_key, b"heylink/1/pair-ack")?,
            }))?;

            let auth = conn.read_json()?;
            verify_auth_initiator(&auth, &keys)?;
            conn.write_json(&json!({
                "t": "auth-ok",
                "proof": crypto::hmac_b64(&keys.session_key, b"heylink/1/auth-responder")?,
            }))?;
        }
        "auth" => {
            if known.is_none() {
                send_error(conn, "not-paired", "this device is not paired");
                bail!("unpaired peer tried to authenticate");
            }
            verify_auth_initiator(&first, &keys)?;
            conn.write_json(&json!({
                "t": "auth-ok",
                "proof": crypto::hmac_b64(&keys.session_key, b"heylink/1/auth-responder")?,
            }))?;
        }
        "error" => {
            bail!(
                "peer error: {}",
                first["message"].as_str().unwrap_or("error")
            );
        }
        other => {
            send_error(conn, "bad-frame", "expected pair or auth");
            bail!("unexpected handshake message: {other}");
        }
    }

    conn.enable_encryption(keys.initiator_to_responder(), keys.responder_to_initiator())?;
    Ok(peer)
}

fn verify_auth_initiator(auth: &Value, keys: &SessionKeys) -> Result<()> {
    if auth["t"] != "auth"
        || !crypto::verify_hmac_b64(
            &keys.session_key,
            b"heylink/1/auth-initiator",
            auth["proof"].as_str().unwrap_or(""),
        )
    {
        bail!("bad authentication proof");
    }
    Ok(())
}
