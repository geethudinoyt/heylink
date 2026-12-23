use anyhow::{Context, Result};
use serde::{Deserialize, Serialize};
use std::{
    fs,
    path::{Path, PathBuf},
};

use crate::util;

pub fn home_dir() -> PathBuf {
    if let Ok(p) = std::env::var("HEYLINK_HOME") {
        return PathBuf::from(p);
    }
    dirs::config_dir()
        .unwrap_or_else(|| PathBuf::from("."))
        .join("HeyLink")
}

pub fn ensure_home() -> Result<PathBuf> {
    let dir = home_dir();
    fs::create_dir_all(&dir).with_context(|| format!("creating {}", dir.display()))?;
    Ok(dir)
}

pub fn default_downloads_dir() -> PathBuf {
    if let Ok(p) = std::env::var("HEYLINK_DOWNLOAD_DIR") {
        return PathBuf::from(p);
    }
    dirs::download_dir()
        .unwrap_or_else(home_dir)
        .join("HeyLink")
}

pub fn identity_path() -> PathBuf {
    home_dir().join("identity.json")
}

pub fn config_path() -> PathBuf {
    home_dir().join("config.json")
}

pub fn peers_path() -> PathBuf {
    home_dir().join("peers.json")
}

pub fn parts_dir() -> PathBuf {
    home_dir().join("parts")
}

pub fn notifications_path() -> PathBuf {
    home_dir().join("notifications.jsonl")
}

pub fn save_json<T: Serialize>(path: &Path, value: &T) -> Result<()> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)?;
    }
    let tmp = path.with_extension("tmp");
    fs::write(&tmp, serde_json::to_vec_pretty(value)?)
        .with_context(|| format!("writing {}", tmp.display()))?;
    if path.exists() {
        fs::remove_file(path).ok();
    }
    fs::rename(&tmp, path).with_context(|| format!("replacing {}", path.display()))?;
    Ok(())
}

#[derive(Serialize, Deserialize, Clone, Debug)]
#[serde(default)]
pub struct Config {
    pub device_name: String,
    pub port: u16,
    pub clipboard_sync: bool,
    pub clipboard_on_connect: bool,
    pub auto_accept: bool,
    pub download_dir: Option<String>,
    pub discovery: bool,
}

impl Default for Config {
    fn default() -> Self {
        Self {
            device_name: util::hostname(),
            port: 47820,
            clipboard_sync: true,
            clipboard_on_connect: false,
            auto_accept: true,
            download_dir: None,
            discovery: true,
        }
    }
}

impl Config {
    pub fn load() -> Result<Self> {
        let path = config_path();
        if path.exists() {
            let bytes = fs::read(&path)?;
            let cfg: Config = serde_json::from_slice(&bytes)
                .with_context(|| format!("parsing {}", path.display()))?;
            Ok(cfg)
        } else {
            let cfg = Config::default();
            save_json(&path, &cfg)?;
            Ok(cfg)
        }
    }

    pub fn save(&self) -> Result<()> {
        save_json(&config_path(), self)
    }

    pub fn receive_dir(&self) -> PathBuf {
        self.download_dir
            .as_ref()
            .map(PathBuf::from)
            .unwrap_or_else(default_downloads_dir)
    }
}

#[derive(Serialize, Deserialize, Clone, Debug)]
pub struct Peer {
    pub id: String,
    pub name: String,
    pub platform: String,
    pub public_b64: String,
    pub fingerprint: String,
    #[serde(default)]
    pub added_at: u64,
    #[serde(default)]
    pub last_seen: u64,
    #[serde(default)]
    pub last_addr: Option<String>,
}

#[derive(Serialize, Deserialize, Default, Debug, Clone)]
pub struct PeerStore {
    #[serde(default)]
    pub peers: Vec<Peer>,
}

impl PeerStore {
    pub fn load() -> Result<Self> {
        let path = peers_path();
        if path.exists() {
            let bytes = fs::read(&path)?;
            let store: PeerStore = serde_json::from_slice(&bytes)
                .with_context(|| format!("parsing {}", path.display()))?;
            Ok(store)
        } else {
            Ok(PeerStore::default())
        }
    }

    pub fn save(&self) -> Result<()> {
        save_json(&peers_path(), self)
    }

    pub fn find_by_id(&self, id: &str) -> Option<&Peer> {
        self.peers.iter().find(|p| p.id == id)
    }

    pub fn find(&self, needle: &str) -> Option<&Peer> {
        let needle = needle.trim();
        self.peers
            .iter()
            .find(|p| p.id == needle)
            .or_else(|| {
                self.peers
                    .iter()
                    .find(|p| p.name.eq_ignore_ascii_case(needle))
            })
    }

    pub fn upsert(&mut self, peer: Peer) {
        if let Some(existing) = self.peers.iter_mut().find(|p| p.id == peer.id) {
            *existing = peer;
        } else {
            self.peers.push(peer);
        }
    }

    pub fn remove(&mut self, needle: &str) -> bool {
        let before = self.peers.len();
        self.peers
            .retain(|p| p.id != needle && !p.name.eq_ignore_ascii_case(needle));
        self.peers.len() != before
    }
}
