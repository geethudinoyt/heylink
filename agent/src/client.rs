use anyhow::{anyhow, bail, Context, Result};
use serde_json::json;
use std::{
    io::{self, Write},
    net::{SocketAddr, TcpListener, TcpStream, ToSocketAddrs},
    path::PathBuf,
    sync::{atomic::AtomicBool, Arc},
    time::Duration,
};

use crate::{
    config::{self, Config, Peer, PeerStore},
    crypto::{self, Identity},
    discovery, handshake, transfer, util,
    wire::Connection,
};

pub fn prompt_pin(pin: &str) -> bool {
    println!();
    println!("  Pairing code:  {pin}");
    println!("  Check that the other device shows the same 6 digits.");
    print!("  Continue? [y/N] ");
    io::stdout().flush().ok();
    let mut answer = String::new();
    if io::stdin().read_line(&mut answer).is_err() {
        return false;
    }
    matches!(answer.trim().to_ascii_lowercase().as_str(), "y" | "yes")
}

fn connect(addr: &str) -> Result<TcpStream> {
    let addrs: Vec<SocketAddr> = addr
        .to_socket_addrs()
        .with_context(|| format!("resolving {addr}"))?
        .collect();
    if addrs.is_empty() {
        bail!("could not resolve {addr}");
    }
    TcpStream::connect(&addrs[..]).with_context(|| format!("connecting to {addr}"))
}

fn addr_from_input(input: &str) -> String {
    if input.contains(':') {
        input.to_string()
    } else {
        format!("{input}:47820")
    }
}

fn ago(timestamp: u64) -> String {
    if timestamp == 0 {
        return "never".to_string();
    }
    let seconds = util::now().saturating_sub(timestamp);
    if seconds < 60 {
        format!("{seconds}s ago")
    } else if seconds < 3600 {
        format!("{}m ago", seconds / 60)
    } else if seconds < 86_400 {
        format!("{}h ago", seconds / 3600)
    } else {
        format!("{}d ago", seconds / 86_400)
    }
}

pub fn init() -> Result<()> {
    config::ensure_home()?;
    let identity = Identity::load_or_create()?;
    let config = Config::load()?;
    println!("initialised HeyLink in {}", config::home_dir().display());
    println!("  device : {} ({})", config.device_name, identity.id);
    println!("  next   : heylink serve");
    Ok(())
}

pub fn setup() -> Result<()> {
    init()?;
    println!();
    println!("Next steps:");
    println!("  1. heylink firewall        once, from an admin terminal");
    println!("  2. heylink pair --qr       scan the code with the HeyLink Android app");
    println!("  3. heylink serve           or: heylink autostart install");
    println!("  no shared Wi-Fi? Use the app's Hotspot or Wi-Fi Direct button, then:");
    println!("     heylink wifi join --ssid <name> --password <password>");
    Ok(())
}

pub fn pair(addr: Option<String>, device: Option<String>, yes: bool) -> Result<()> {    let config = Config::load()?;
    let identity = Identity::load_or_create()?;
    let mut peers = PeerStore::load()?;

    let target = match (addr, device) {
        (Some(addr), _) => addr_from_input(&addr),
        (None, Some(device)) => {
            let found = discovery::discover_for(Duration::from_secs(4), &identity.id)
                .context("discovery unavailable; pass --addr <ip[:port]> instead")?;
            let peer = found
                .iter()
                .find(|p| p.id == device || p.name.eq_ignore_ascii_case(&device))
                .with_context(|| format!("no device named {device} on this network"))?;
            peer.addr.to_string()
        }
        (None, None) => bail!("use --addr <ip[:port]> or --device <name>"),
    };

    println!("pairing with {target} ...");
    let stream = connect(&target)?;
    let mut conn = Connection::new(stream)?;
    let mut confirm = |pin: &str| {
        if yes {
            println!("pairing code {pin} (auto-confirmed)");
            true
        } else {
            prompt_pin(pin)
        }
    };
    let info = handshake::handshake_initiator(
        &mut conn,
        &identity,
        &config.device_name,
        &peers,
        &mut confirm,
        None,
    )?;

    let existing = peers.find_by_id(&info.id).cloned();
    peers.upsert(Peer {
        id: info.id.clone(),
        name: info.name.clone(),
        platform: info.platform.clone(),
        public_b64: info.public_b64.clone(),
        fingerprint: crypto::fingerprint(&info.public_b64)?,
        added_at: existing.as_ref().map(|p| p.added_at).unwrap_or_else(util::now),
        last_seen: util::now(),
        last_addr: Some(target.clone()),
    });
    peers.save()?;
    println!("paired with {} ({}) at {target}", info.name, info.id);
    Ok(())
}

/// Waits for one incoming connection and pairs it. Used to pair a phone that
/// starts the connection, and for two-PC setups.
pub fn pair_listen(port: Option<u16>, yes: bool) -> Result<()> {    let config = Config::load()?;
    let identity = Identity::load_or_create()?;
    let mut peers = PeerStore::load()?;
    let port = port.unwrap_or(config.port);
    let listener = TcpListener::bind(("0.0.0.0", port))
        .with_context(|| format!("binding TCP port {port}"))?;
    let actual = listener.local_addr()?.port();

    println!("HeyLink pairing mode");
    println!("  device : {} ({})", config.device_name, identity.id);
    println!("  listen : 0.0.0.0:{actual}");
    println!("  waiting for a device to connect ...");

    let dir = discovery::directory();
    if let Err(err) = discovery::start_listener(dir.clone(), identity.id.clone()) {
        eprintln!("discovery listener: {err}");
    }
    let pairing = Arc::new(AtomicBool::new(true));
    if let Err(err) = discovery::start_announcer(
        identity.id.clone(),
        config.device_name.clone(),
        std::env::consts::OS.to_string(),
        actual,
        pairing,
    ) {
        eprintln!("discovery announcer: {err}");
    }

    let (stream, addr) = listener.accept()?;
    println!("incoming connection from {addr}");
    let mut conn = Connection::new(stream)?;
    let mut confirm = |pin: &str| {
        if yes {
            println!("pairing code {pin} (auto-confirmed)");
            true
        } else {
            prompt_pin(pin)
        }
    };
    let info = handshake::handshake_responder(
        &mut conn,
        &identity,
        &config.device_name,
        &mut peers,
        true,
        &mut confirm,
        None,
    )?;

    let existing = peers.find_by_id(&info.id).cloned();
    let discovered_addr = discovery::snapshot(&dir)
        .into_iter()
        .find(|d| d.id == info.id)
        .map(|d| d.addr.to_string());
    peers.upsert(Peer {
        id: info.id.clone(),
        name: info.name.clone(),
        platform: info.platform.clone(),
        public_b64: info.public_b64.clone(),
        fingerprint: crypto::fingerprint(&info.public_b64)?,
        added_at: existing.as_ref().map(|p| p.added_at).unwrap_or_else(util::now),
        last_seen: util::now(),
        last_addr: discovered_addr
            .or_else(|| existing.and_then(|p| p.last_addr))
            .or_else(|| Some(format!("{}:47820", addr.ip()))),
    });
    peers.save()?;
    println!("paired with {} ({})", info.name, info.id);
    Ok(())
}

fn resolve_send_target(to: &str, identity: &Identity, peers: &PeerStore) -> Result<String> {
    if to.contains(':') {
        return Ok(to.to_string());
    }
    if let Some(peer) = peers.find(to) {
        if let Some(addr) = &peer.last_addr {
            return Ok(addr.clone());
        }
        let found = discovery::discover_for(Duration::from_secs(4), &identity.id)
            .context("discovery unavailable; use --to <ip[:port]>")?;
        if let Some(found) = found.iter().find(|d| d.id == peer.id) {
            return Ok(found.addr.to_string());
        }
        bail!(
            "no address for {}; run it once with --to <ip[:port]>",
            peer.name
        );
    }
    let found = discovery::discover_for(Duration::from_secs(4), &identity.id)
        .context("discovery unavailable; use --to <ip[:port]>")?;
    let device = found
        .iter()
        .find(|d| d.id == to || d.name.eq_ignore_ascii_case(to))
        .with_context(|| format!("no device named {to} found"))?;
    Ok(device.addr.to_string())
}

pub fn send(paths: Vec<PathBuf>, to: &str) -> Result<()> {
    let config = Config::load()?;
    let identity = Identity::load_or_create()?;
    let mut peers = PeerStore::load()?;

    let target = resolve_send_target(to, &identity, &peers)?;
    println!("connecting to {target} ...");
    let stream = connect(&target)?;
    let mut conn = Connection::new(stream)?;
    let mut confirm = prompt_pin;
    let info = handshake::handshake_initiator(
        &mut conn,
        &identity,
        &config.device_name,
        &peers,
        &mut confirm,
        None,
    )?;

    let existing = peers.find_by_id(&info.id).cloned();
    peers.upsert(Peer {
        id: info.id.clone(),
        name: info.name.clone(),
        platform: info.platform.clone(),
        public_b64: info.public_b64.clone(),
        fingerprint: crypto::fingerprint(&info.public_b64)?,
        added_at: existing.as_ref().map(|p| p.added_at).unwrap_or_else(util::now),
        last_seen: util::now(),
        last_addr: Some(target),
    });
    peers.save()?;

    let mut files = Vec::new();
    for root in &paths {
        files.extend(transfer::collect_files(root)?);
    }
    if files.is_empty() {
        bail!("nothing to send");
    }

    let (mut reader, mut writer) = conn.split();
    for (path, name) in files {
        transfer::send_file(&mut writer, &mut reader, &path, &name)?;
    }
    println!("all transfers finished");
    Ok(())
}

pub fn devices() -> Result<()> {
    let identity = Identity::load_or_create()?;
    let peers = PeerStore::load()?;

    if peers.peers.is_empty() {
        println!("Trusted devices: none (pair one with `heylink pair`)");
    } else {
        println!("Trusted devices:");
        for peer in &peers.peers {
            println!(
                "  {:<24} {:<18} {:<8} last seen {}",
                peer.name,
                peer.id,
                peer.platform,
                ago(peer.last_seen)
            );
        }
    }

    println!();
    match discovery::discover_for(Duration::from_secs(4), &identity.id) {
        Ok(found) if found.is_empty() => println!("No devices discovered on this network."),
        Ok(found) => {
            println!("Discovered now:");
            for device in found {
                println!(
                    "  {:<24} {:<18} {:<8} {}{}",
                    device.name,
                    device.id,
                    device.platform,
                    device.addr,
                    if device.pairing { "  [pairing open]" } else { "" }
                );
            }
        }
        Err(err) => println!("Live discovery unavailable ({err}). Use --addr with pair/send."),
    }
    Ok(())
}

pub fn peers_list() -> Result<()> {
    let peers = PeerStore::load()?;
    if peers.peers.is_empty() {
        println!("No trusted devices.");
        return Ok(());
    }
    for peer in &peers.peers {
        println!(
            "{}  {}  {}  {}  last seen {}",
            peer.id,
            peer.name,
            peer.platform,
            peer.last_addr.as_deref().unwrap_or("-"),
            ago(peer.last_seen)
        );
    }
    Ok(())
}

pub fn peers_forget(needle: &str) -> Result<()> {
    let mut peers = PeerStore::load()?;
    if peers.remove(needle) {
        peers.save()?;
        println!("forgotten {needle}");
    } else {
        println!("no peer matched {needle}");
    }
    Ok(())
}

pub fn clipboard_status() -> Result<()> {
    let config = Config::load()?;
    println!(
        "clipboard sync: {}",
        if config.clipboard_sync { "on" } else { "off" }
    );
    println!(
        "push current clipboard on connect: {}",
        if config.clipboard_on_connect { "on" } else { "off" }
    );
    Ok(())
}

pub fn clipboard_set(on: bool) -> Result<()> {
    let mut config = Config::load()?;
    config.clipboard_sync = on;
    config.save()?;
    println!(
        "clipboard sync {} (restart `heylink serve` to apply)",
        if on { "enabled" } else { "disabled" }
    );
    Ok(())
}

pub fn config_list() -> Result<()> {
    let config = Config::load()?;
    println!("home            = {}", config::home_dir().display());
    println!("device_name     = {}", config.device_name);
    println!("port            = {}", config.port);
    println!("clipboard_sync  = {}", config.clipboard_sync);
    println!("clipboard_on_connect = {}", config.clipboard_on_connect);
    println!("auto_accept     = {}", config.auto_accept);
    println!("discovery       = {}", config.discovery);
    println!(
        "download_dir    = {}",
        config
            .download_dir
            .clone()
            .unwrap_or_else(|| config::default_downloads_dir().display().to_string())
    );
    Ok(())
}

fn parse_bool(value: &str) -> Result<bool> {
    match value.to_ascii_lowercase().as_str() {
        "1" | "true" | "yes" | "on" => Ok(true),
        "0" | "false" | "no" | "off" => Ok(false),
        _ => bail!("expected true/false, got {value}"),
    }
}

pub fn config_get(key: &str) -> Result<()> {
    let config = Config::load()?;
    let value = match key {
        "device_name" => config.device_name,
        "port" => config.port.to_string(),
        "clipboard_sync" => config.clipboard_sync.to_string(),
        "clipboard_on_connect" => config.clipboard_on_connect.to_string(),
        "auto_accept" => config.auto_accept.to_string(),
        "discovery" => config.discovery.to_string(),
        "download_dir" => config
            .download_dir
            .unwrap_or_else(|| config::default_downloads_dir().display().to_string()),
        other => bail!("unknown setting {other}"),
    };
    println!("{value}");
    Ok(())
}

pub fn config_set(key: &str, value: &str) -> Result<()> {
    let mut config = Config::load()?;
    match key {
        "device_name" => config.device_name = value.to_string(),
        "port" => config.port = value.parse().context("port must be a number")?,
        "clipboard_sync" => config.clipboard_sync = parse_bool(value)?,
        "clipboard_on_connect" => config.clipboard_on_connect = parse_bool(value)?,
        "auto_accept" => config.auto_accept = parse_bool(value)?,
        "discovery" => config.discovery = parse_bool(value)?,
        "download_dir" => {
            config.download_dir = if value.is_empty() || value == "default" {
                None
            } else {
                Some(value.to_string())
            }
        }
        other => bail!("unknown setting {other}"),
    }
    config.save()?;
    println!("{key} updated");
    Ok(())
}

pub fn status() -> Result<()> {
    let identity = Identity::load_or_create()?;
    let config = Config::load()?;
    let peers = PeerStore::load()?;
    println!("HeyLink status");
    println!("  home        : {}", config::home_dir().display());
    println!("  device      : {} ({})", config.device_name, identity.id);
    println!("  fingerprint : {}", crypto::fingerprint(&identity.public_b64)?);
    println!("  port        : {}", config.port);
    println!(
        "  clipboard   : {}",
        if config.clipboard_sync { "on" } else { "off" }
    );
    println!("  trusted     : {} peer(s)", peers.peers.len());
    println!(
        "  autostart   : {}",
        if crate::autostart::is_installed()? {
            "installed"
        } else {
            "not installed"
        }
    );
    println!("  receive dir : {}", config.receive_dir().display());
    Ok(())
}

pub fn text_message(to: &str, text: &str) -> Result<()> {
    let config = Config::load()?;
    let identity = Identity::load_or_create()?;
    let peers = PeerStore::load()?;
    let target = resolve_send_target(to, &identity, &peers)?;
    let stream = connect(&target)?;
    let mut conn = Connection::new(stream)?;
    let mut confirm = prompt_pin;
    handshake::handshake_initiator(
        &mut conn,
        &identity,
        &config.device_name,
        &peers,
        &mut confirm,
        None,
    )?;
    conn.write_json(&json!({"t": "text", "text": text}))?;
    Ok(())
}

fn local_ip() -> Option<String> {
    // Connecting a UDP socket sends no packet but makes the OS pick the
    // interface it would use, which gives us the address the phone can reach.
    let socket = std::net::UdpSocket::bind("0.0.0.0:0").ok()?;
    socket.connect("192.0.2.1:9").ok()?;
    socket.local_addr().ok().map(|addr| addr.ip().to_string())
}

fn qr_matrix(data: &str) -> Result<(usize, Vec<bool>)> {
    let code = qrcode::QrCode::with_error_correction_level(data.as_bytes(), qrcode::EcLevel::L)
        .map_err(|err| anyhow!("QR generation failed: {err}"))?;
    let width = code.width();
    let modules = code
        .to_colors()
        .into_iter()
        .map(|color| color == qrcode::Color::Dark)
        .collect();
    Ok((width, modules))
}

fn qr_dark(
    modules: &[bool],
    width: usize,
    quiet: usize,
    x: usize,
    y: usize,
) -> bool {
    if x < quiet || y < quiet || x >= width + quiet || y >= width + quiet {
        return false;
    }
    modules[(y - quiet) * width + (x - quiet)]
}

fn render_qr_unicode(data: &str) -> Result<String> {
    let (width, modules) = qr_matrix(data)?;
    let quiet = 4usize;
    let total = width + quiet * 2;
    let mut out = String::new();
    // Black modules on a white background, whatever the terminal theme is.
    out.push_str("\x1b[30;47m");
    let mut y = 0;
    while y < total {
        for x in 0..total {
            let top = qr_dark(&modules, width, quiet, x, y);
            let bottom = qr_dark(&modules, width, quiet, x, y + 1);
            out.push(match (top, bottom) {
                (true, true) => '\u{2588}',
                (true, false) => '\u{2580}',
                (false, true) => '\u{2584}',
                (false, false) => ' ',
            });
        }
        out.push('\n');
        y += 2;
    }
    out.push_str("\x1b[0m");
    Ok(out)
}

fn render_qr_ascii(data: &str) -> Result<String> {
    let (width, modules) = qr_matrix(data)?;
    let quiet = 4usize;
    let total = width + quiet * 2;
    let mut out = String::new();
    out.push_str("\x1b[30;47m");
    for y in 0..total {
        for x in 0..total {
            if qr_dark(&modules, width, quiet, x, y) {
                out.push_str("##");
            } else {
                out.push_str("  ");
            }
        }
        out.push('\n');
    }
    out.push_str("\x1b[0m");
    Ok(out)
}

/// The Windows console may be on a legacy code page (437 by default), which
/// would mangle the block characters. Switch to UTF-8 just while printing.
#[cfg(windows)]
fn with_utf8_console<F: FnOnce() -> R, R>(f: F) -> R {
    #[link(name = "kernel32")]
    extern "system" {
        fn GetConsoleOutputCP() -> u32;
        fn SetConsoleOutputCP(code_page: u32) -> i32;
    }
    let previous = unsafe { GetConsoleOutputCP() };
    if previous != 0 && previous != 65001 {
        unsafe {
            SetConsoleOutputCP(65001);
        }
    }
    let result = f();
    use std::io::Write;
    let _ = std::io::stdout().flush();
    if previous != 0 && previous != 65001 {
        unsafe {
            SetConsoleOutputCP(previous);
        }
    }
    result
}

#[cfg(not(windows))]
fn with_utf8_console<F: FnOnce() -> R, R>(f: F) -> R {
    f()
}

/// One-time QR pairing: prints a code, waits for exactly one phone, and
/// accepts it only if it proves it scanned the code (one-time token).
pub fn pair_qr(port: Option<u16>, ip_override: Option<String>, ascii: bool) -> Result<()> {
    let config = Config::load()?;
    let identity = Identity::load_or_create()?;
    let mut peers = PeerStore::load()?;

    let port = port.unwrap_or(config.port);
    let listener = TcpListener::bind(("0.0.0.0", port))
        .with_context(|| format!("binding TCP port {port} (is the daemon already running?)"))?;
    let actual_port = listener.local_addr()?.port();

    let ip = match ip_override {
        Some(ip) => ip,
        None => local_ip().context(
            "could not work out a local IP address; pass one with --ip <address>",
        )?,
    };
    let token = util::random_hex(16);
    let fingerprint = crypto::fingerprint(&identity.public_b64)?;
    let uri = format!(
        "heylink://pair?v=1&addr={ip}:{actual_port}&fp={fingerprint}&token={token}"
    );

    println!("HeyLink one-time pairing\n");
    if ascii {
        println!("{}", render_qr_ascii(&uri)?);
    } else {
        let qr = render_qr_unicode(&uri)?;
        with_utf8_console(|| println!("{qr}"));
    }
    println!("If the QR code does not scan, paste this into the app:");
    println!("  {uri}\n");
    println!("This code is valid for one connection only. Waiting for the phone ...");

    let (stream, peer_addr) = listener.accept()?;
    println!("incoming connection from {peer_addr}");
    let mut conn = Connection::new(stream)?;
    let mut deny_pin = |_pin: &str| false;
    let info = handshake::handshake_responder(
        &mut conn,
        &identity,
        &config.device_name,
        &mut peers,
        true,
        &mut deny_pin,
        Some(&token),
    )?;

    let existing = peers.find_by_id(&info.id).cloned();
    peers.upsert(Peer {
        id: info.id.clone(),
        name: info.name.clone(),
        platform: info.platform.clone(),
        public_b64: info.public_b64.clone(),
        fingerprint: crypto::fingerprint(&info.public_b64)?,
        added_at: existing.as_ref().map(|p| p.added_at).unwrap_or_else(util::now),
        last_seen: util::now(),
        last_addr: existing
            .and_then(|p| p.last_addr)
            .or_else(|| Some(format!("{}:47820", peer_addr.ip()))),
    });
    peers.save()?;
    println!("paired with {} ({})", info.name, info.id);
    println!("Next: run `heylink serve` on this PC and keep the phone app running.");
    Ok(())
}
