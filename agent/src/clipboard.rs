use anyhow::Result;
use arboard::Clipboard;
use sha2::{Digest, Sha256};
use std::{
    collections::HashMap,
    sync::{Arc, Mutex},
    thread,
    time::{Duration, Instant},
};

pub const MAX_CLIPBOARD_TEXT: usize = 256 * 1024;

pub fn hash_text(text: &str) -> String {
    hex::encode(Sha256::digest(text.as_bytes()))
}

#[derive(Default)]
pub struct RecentHashes {
    seen: HashMap<String, Instant>,
}

impl RecentHashes {
    pub fn remember(&mut self, hash: String) {
        self.prune();
        self.seen.insert(hash, Instant::now());
    }

    pub fn contains(&mut self, hash: &str) -> bool {
        self.prune();
        self.seen.contains_key(hash)
    }

    fn prune(&mut self) {
        self.seen.retain(|_, at| at.elapsed() < Duration::from_secs(10));
    }
}

pub type Recent = Arc<Mutex<RecentHashes>>;

pub fn recent() -> Recent {
    Arc::new(Mutex::new(RecentHashes::default()))
}

/// Watches the Windows clipboard and calls `on_change` for genuinely new text.
pub fn spawn_watcher(recent: Recent, on_change: Arc<dyn Fn(String) + Send + Sync>) {
    thread::spawn(move || {
        let mut clipboard = match Clipboard::new() {
            Ok(clipboard) => clipboard,
            Err(err) => {
                eprintln!("clipboard unavailable: {err}");
                return;
            }
        };
        let mut last = clipboard
            .get_text()
            .map(|text| hash_text(&text))
            .unwrap_or_default();
        loop {
            thread::sleep(Duration::from_millis(500));
            let Ok(text) = clipboard.get_text() else {
                continue;
            };
            if text.is_empty() || text.len() > MAX_CLIPBOARD_TEXT {
                continue;
            }
            let hash = hash_text(&text);
            if hash != last {
                last = hash.clone();
                let duplicate = recent.lock().unwrap().contains(&hash);
                if !duplicate {
                    on_change(text);
                }
            }
        }
    });
}

/// Writes text received from a peer into the local clipboard and remembers
/// its hash so the watcher does not send it straight back.
pub fn apply_remote(text: &str, hash: &str, recent: &Recent) -> Result<()> {
    if text.is_empty() || text.len() > MAX_CLIPBOARD_TEXT {
        return Ok(());
    }
    recent.lock().unwrap().remember(hash.to_string());
    let mut clipboard = Clipboard::new()?;
    clipboard.set_text(text.to_string())?;
    Ok(())
}
