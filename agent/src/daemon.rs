use anyhow::{Context, Result};
use serde_json::{json, Value};
use std::{
    collections::HashMap,
    io::ErrorKind,
    net::TcpListener,
    sync::{
        atomic::AtomicBool,
        mpsc::{self, RecvTimeoutError, Sender},
        Arc, Mutex,
    },
    thread,
    time::Duration,
};

use crate::{
    clipboard,
    config::{self, Config, PeerStore},
    crypto::Identity,
    discovery,
    handshake,
    transfer::{self, ReceiveContext},
    util,
    wire::{Connection, TYPE_JSON},
};

pub type Registry = Arc<Mutex<HashMap<String, Sender<Value>>>>;

pub fn run(port_override: Option<u16>, no_clipboard: bool, no_discovery: bool) -> Result<()> {
    config::ensure_home()?;
    let config = Config::load()?;
    let identity = Arc::new(Identity::load_or_create()?);
    let peers = Arc::new(Mutex::new(PeerStore::load()?));
    let port = port_override.unwrap_or(config.port);

    let listener = TcpListener::bind(("0.0.0.0", port))
        .with_context(|| format!("binding TCP port {port} (already running?)"))?;
    let actual_port = listener.local_addr()?.port();

    println!("HeyLink daemon");
    println!("  device : {}  ({})", config.device_name, identity.id);
    println!("  listen : 0.0.0.0:{actual_port}");
    println!("  files  : {}", config.receive_dir().display());
    println!(
        "  clip   : {}",
        if config.clipboard_sync && !no_clipboard {
            "on"
        } else {
            "off"
        }
    );
    println!("  stop   : Ctrl+C");

    if !no_discovery && config.discovery {
        let dir = discovery::directory();
        if let Err(err) = discovery::start_listener(dir, identity.id.clone()) {
            eprintln!("discovery listener: {err:#}");
        }
        let pairing = Arc::new(AtomicBool::new(false));
        if let Err(err) = discovery::start_announcer(
            identity.id.clone(),
            config.device_name.clone(),
            std::env::consts::OS.to_string(),
            actual_port,
            pairing,
        ) {
            eprintln!("discovery announcer: {err:#}");
        }
    }

    let registry: Registry = Arc::new(Mutex::new(HashMap::new()));
    let recent = clipboard::recent();

    if config.clipboard_sync && !no_clipboard {
        let registry = registry.clone();
        let origin = identity.id.clone();
        clipboard::spawn_watcher(
            recent.clone(),
            Arc::new(move |text: String| {
                let hash = clipboard::hash_text(&text);
                let message = json!({
                    "t": "clip",
                    "text": text,
                    "ts": util::now(),
                    "origin": origin,
                    "hash": hash,
                });
                broadcast(&registry, &message);
            }),
        );
    }

    for stream in listener.incoming() {
        match stream {
            Ok(stream) => {
                let identity = identity.clone();
                let peers = peers.clone();
                let registry = registry.clone();
                let recent = recent.clone();
                let config = config.clone();
                thread::spawn(move || {
                    if let Err(err) =
                        handle_connection(stream, identity, peers, registry, recent, config)
                    {
                        eprintln!("connection: {err:#}");
                    }
                });
            }
            Err(err) => eprintln!("accept: {err}"),
        }
    }
    Ok(())
}

pub fn broadcast(registry: &Registry, value: &Value) {
    let mut guard = registry.lock().unwrap();
    guard.retain(|_, tx| tx.send(value.clone()).is_ok());
}

fn handle_connection(
    stream: std::net::TcpStream,
    identity: Arc<Identity>,
    peers: Arc<Mutex<PeerStore>>,
    registry: Registry,
    recent: clipboard::Recent,
    config: Config,
) -> Result<()> {
    let remote_ip = stream.peer_addr().ok().map(|addr| addr.ip().to_string());
    let mut conn = Connection::new(stream)?;

    // The daemon has no UI, so it never accepts a new pairing on its own.
    // Pair from the CLI (`heylink pair`) or from the Android app while the
    // CLI pairing command is running.
    let mut deny_pin = |_pin: &str| false;
    let peer = {
        let mut temp = peers.lock().unwrap().clone();
        handshake::handshake_responder(
            &mut conn,
            &identity,
            &config.device_name,
            &mut temp,
            false,
            &mut deny_pin,
            None,
        )?
    };
    println!("connected: {} ({}) caps={:?}", peer.name, peer.id, peer.caps);

    {
        let mut store = peers.lock().unwrap();
        if let Some(stored) = store.peers.iter_mut().find(|p| p.id == peer.id) {
            stored.last_seen = util::now();
            // Never store the peer's ephemeral source port: use the listening
            // port it advertised, or keep what pairing already knows.
            if let Some(ip) = &remote_ip {
                if peer.listen_port > 0 {
                    stored.last_addr = Some(format!("{ip}:{}", peer.listen_port));
                } else if stored.last_addr.is_none() {
                    stored.last_addr = Some(format!("{ip}:47820"));
                }
            }
        }
        if let Err(err) = store.save() {
            eprintln!("saving peers: {err}");
        }
    }

    let (mut reader, mut writer) = conn.split();
    let (tx, rx) = mpsc::channel::<Value>();
    registry.lock().unwrap().insert(peer.id.clone(), tx.clone());

    let writer_handle = thread::spawn(move || {
        loop {
            match rx.recv_timeout(Duration::from_secs(30)) {
                Ok(value) => {
                    if writer.write_json(&value).is_err() {
                        break;
                    }
                }
                Err(RecvTimeoutError::Timeout) => {
                    if writer
                        .write_json(&json!({"t": "ping", "ts": util::now()}))
                        .is_err()
                    {
                        break;
                    }
                }
                Err(RecvTimeoutError::Disconnected) => break,
            }
        }
        writer.shutdown();
    });

    if config.clipboard_on_connect {
        if let Ok(mut clipboard) = arboard::Clipboard::new() {
            if let Ok(text) = clipboard.get_text() {
                if text.len() <= clipboard::MAX_CLIPBOARD_TEXT {
                    let _ = tx.send(json!({
                        "t": "clip",
                        "text": text,
                        "ts": util::now(),
                        "origin": identity.id,
                        "hash": clipboard::hash_text(&text),
                    }));
                }
            }
        }
    }

    let receive_ctx = ReceiveContext {
        dest_dir: config.receive_dir(),
        parts_dir: config::parts_dir(),
    };

    loop {
        match reader.read_frame() {
            Ok(frame) => {
                if frame.ftype != TYPE_JSON {
                    continue;
                }
                let Ok(message) = serde_json::from_slice::<Value>(&frame.payload) else {
                    continue;
                };
                match message["t"].as_str().unwrap_or("") {
                    "clip" => {
                        let text = message["text"].as_str().unwrap_or("");
                        let hash = message["hash"].as_str().unwrap_or("");
                        if let Err(err) = clipboard::apply_remote(text, hash, &recent) {
                            eprintln!("clipboard: {err}");
                        }
                    }
                    "ping" => {
                        let _ = tx.send(json!({"t": "pong", "ts": message["ts"].clone()}));
                    }
                    "pong" => {}
                    "text" => {
                        println!("[text] {}", message["text"].as_str().unwrap_or(""));
                    }
                    "notify" => {
                        let entry = json!({
                            "app": message["app"].as_str().unwrap_or("phone"),
                            "title": message["title"].as_str().unwrap_or(""),
                            "text": message["text"].as_str().unwrap_or(""),
                            "ts": message["ts"].as_u64().unwrap_or_else(util::now),
                        });
                        println!(
                            "[notification] {}: {} - {}",
                            entry["app"].as_str().unwrap_or(""),
                            entry["title"].as_str().unwrap_or(""),
                            entry["text"].as_str().unwrap_or("")
                        );
                        let path = config::notifications_path();
                        if std::fs::metadata(&path).map(|m| m.len() > 1024 * 1024).unwrap_or(false) {
                            let _ = std::fs::remove_file(&path);
                        }
                        if let Ok(mut file) = std::fs::OpenOptions::new()
                            .create(true)
                            .append(true)
                            .open(&path)
                        {
                            use std::io::Write as _;
                            let _ = writeln!(file, "{entry}");
                        }
                    }
                    "file-offer" => {
                        if config.auto_accept {
                            if let Err(err) =
                                transfer::receive_file(&mut reader, &tx, &message, &receive_ctx)
                            {
                                eprintln!("receive: {err:#}");
                            }
                        } else {
                            let _ = tx.send(json!({
                                "t": "file-reject",
                                "xfer": message["xfer"],
                                "reason": "auto-accept is disabled on this device",
                            }));
                        }
                    }
                    "bye" => break,
                    "error" => {
                        eprintln!("peer error: {message}");
                        break;
                    }
                    _ => {}
                }
            }
            Err(err) => {
                if !is_disconnect(&err) {
                    eprintln!("read: {err:#}");
                }
                break;
            }
        }
    }

    registry.lock().unwrap().remove(&peer.id);
    drop(tx);
    reader.shutdown();
    let _ = writer_handle.join();
    println!("disconnected: {}", peer.name);
    Ok(())
}

fn is_disconnect(err: &anyhow::Error) -> bool {
    if let Some(io) = err.downcast_ref::<std::io::Error>() {
        matches!(
            io.kind(),
            ErrorKind::UnexpectedEof
                | ErrorKind::ConnectionReset
                | ErrorKind::ConnectionAborted
                | ErrorKind::BrokenPipe
                | ErrorKind::TimedOut
                | ErrorKind::WouldBlock
        )
    } else {
        false
    }
}
