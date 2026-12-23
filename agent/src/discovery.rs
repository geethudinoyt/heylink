use anyhow::{Context, Result};
use serde::{Deserialize, Serialize};
use std::{
    collections::HashMap,
    net::{SocketAddr, UdpSocket},
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Mutex,
    },
    thread,
    time::{Duration, Instant},
};

pub const DISCOVERY_PORT: u16 = 47821;
const PEER_TTL: Duration = Duration::from_secs(10);

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Announce {
    pub t: String,
    pub v: u32,
    pub id: String,
    pub name: String,
    pub platform: String,
    pub port: u16,
    #[serde(default)]
    pub pairing: bool,
    #[serde(default)]
    pub ts: u64,
}

#[derive(Clone, Debug)]
pub struct Discovered {
    pub id: String,
    pub name: String,
    pub platform: String,
    pub addr: SocketAddr,
    pub pairing: bool,
    pub last_seen: Instant,
}

pub type Directory = Arc<Mutex<HashMap<String, Discovered>>>;

pub fn directory() -> Directory {
    Arc::new(Mutex::new(HashMap::new()))
}

pub fn snapshot(dir: &Directory) -> Vec<Discovered> {
    let mut guard = dir.lock().unwrap();
    guard.retain(|_, peer| peer.last_seen.elapsed() < PEER_TTL);
    let mut list: Vec<Discovered> = guard.values().cloned().collect();
    list.sort_by(|a, b| {
        b.last_seen
            .cmp(&a.last_seen)
            .then_with(|| a.name.to_lowercase().cmp(&b.name.to_lowercase()))
    });
    list
}

fn ingest(dir: &Directory, own_id: &str, data: &[u8], src: SocketAddr) {
    let Ok(announce) = serde_json::from_slice::<Announce>(data) else {
        return;
    };
    if announce.t != "heylink-announce"
        || announce.v != 1
        || announce.id == own_id
        || announce.port == 0
    {
        return;
    }
    let addr = SocketAddr::new(src.ip(), announce.port);
    dir.lock().unwrap().insert(
        announce.id.clone(),
        Discovered {
            id: announce.id,
            name: announce.name,
            platform: announce.platform,
            addr,
            pairing: announce.pairing,
            last_seen: Instant::now(),
        },
    );
}

fn bind_discovery() -> Result<UdpSocket> {
    // SO_REUSEADDR lets `heylink devices` listen while the daemon already
    // owns the discovery port; broadcast datagrams are delivered to both.
    let socket = socket2::Socket::new(
        socket2::Domain::IPV4,
        socket2::Type::DGRAM,
        Some(socket2::Protocol::UDP),
    )?;
    #[cfg(windows)]
    socket.set_reuse_address(true)?;
    socket.bind(&SocketAddr::from(([0, 0, 0, 0], DISCOVERY_PORT)).into())?;
    let socket: UdpSocket = socket.into();
    socket.set_read_timeout(Some(Duration::from_millis(500)))?;
    Ok(socket)
}

fn pump(socket: &UdpSocket, dir: &Directory, own_id: &str, until: Option<Instant>) {
    loop {
        if let Some(deadline) = until {
            if Instant::now() >= deadline {
                break;
            }
        }
        let mut buf = [0u8; 2048];
        if let Ok((n, src)) = socket.recv_from(&mut buf) {
            ingest(dir, own_id, &buf[..n], src);
        }
        dir.lock()
            .unwrap()
            .retain(|_, peer| peer.last_seen.elapsed() < PEER_TTL);
    }
}

/// Binds the discovery port and keeps the directory updated forever.
pub fn start_listener(dir: Directory, own_id: String) -> Result<()> {
    let socket = bind_discovery()
        .context("binding UDP discovery port (is another HeyLink instance running?)")?;
    thread::spawn(move || pump(&socket, &dir, &own_id, None));
    Ok(())
}

/// Broadcasts this device's presence every 3 seconds.
pub fn start_announcer(
    id: String,
    name: String,
    platform: String,
    port: u16,
    pairing: Arc<AtomicBool>,
) -> Result<()> {
    let socket = UdpSocket::bind(("0.0.0.0", 0))?;
    socket.set_broadcast(true)?;
    thread::spawn(move || loop {
        let announce = Announce {
            t: "heylink-announce".to_string(),
            v: 1,
            id: id.clone(),
            name: name.clone(),
            platform: platform.clone(),
            port,
            pairing: pairing.load(Ordering::Relaxed),
            ts: crate::util::now(),
        };
        if let Ok(data) = serde_json::to_vec(&announce) {
            let _ = socket.send_to(&data, ("255.255.255.255", DISCOVERY_PORT));
        }
        thread::sleep(Duration::from_secs(3));
    });
    Ok(())
}

/// Listens for `duration` and returns what was seen. If the port is taken
/// (the daemon is already listening), returns an error so the caller can
/// fall back to manual addresses.
pub fn discover_for(duration: Duration, own_id: &str) -> Result<Vec<Discovered>> {
    let dir = directory();
    let socket = bind_discovery()
        .context("binding UDP discovery port (is the HeyLink daemon running?)")?;
    pump(&socket, &dir, own_id, Some(Instant::now() + duration));
    Ok(snapshot(&dir))
}
