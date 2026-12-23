#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use eframe::egui;
use heylink::{
    autostart,
    client::{self, PairEvent, PairQrSession},
    config::{Config, Peer, PeerStore},
    crypto::Identity,
    discovery::{self, Discovered},
    qr,
};
use std::{
    path::PathBuf,
    process::{Child, Command, Stdio},
    sync::{Arc, Mutex},
    thread,
    time::Duration,
};

fn main() -> eframe::Result<()> {
    // Headless bridge mode: used by autostart and by the GUI's Start button.
    if std::env::args().any(|arg| arg == "--background") {
        if let Err(err) = heylink::daemon::run(None, false, false) {
            eprintln!("{err:#}");
            std::process::exit(1);
        }
        return Ok(());
    }

    let options = eframe::NativeOptions {
        viewport: egui::ViewportBuilder::default()
            .with_inner_size([1100.0, 800.0])
            .with_min_inner_size([560.0, 480.0])
            .with_maximized(true)
            .with_title("HeyLink"),
        ..Default::default()
    };
    eframe::run_native(
        "HeyLink",
        options,
        Box::new(|_cc| Ok(Box::new(LinkApp::new()))),
    )
}

struct LinkApp {
    config: Config,
    identity_id: String,
    peers: Vec<Peer>,
    daemon: Option<Child>,
    discovered: Arc<Mutex<Vec<Discovered>>>,
    events: Arc<Mutex<Vec<String>>>,
    pairing: Option<PairQrSession>,
    pairing_open: bool,
    show_settings: bool,
    autostart_installed: bool,
    device_name_edit: String,
    port_edit: String,
    clipboard_edit: bool,
    send_peer: String,
    notifications: Vec<PhoneNotification>,
    update_available: Arc<Mutex<Option<String>>>,
    first_frame: bool,
}

impl LinkApp {
    fn new() -> Self {
        let config = Config::load().unwrap_or_default();
        let identity_id = Identity::load_or_create()
            .map(|identity| identity.id)
            .unwrap_or_default();
        let peers = PeerStore::load().map(|store| store.peers).unwrap_or_default();
        let discovered = Arc::new(Mutex::new(Vec::new()));
        let events = Arc::new(Mutex::new(Vec::new()));

        {
            let discovered = discovered.clone();
            let own_id = identity_id.clone();
            thread::spawn(move || loop {
                if let Ok(found) = discovery::discover_for(Duration::from_secs(6), &own_id) {
                    *discovered.lock().unwrap() = found;
                }
                thread::sleep(Duration::from_secs(4));
            });
        }

        let autostart_installed = autostart::is_installed().unwrap_or(false);
        let update_available: Arc<Mutex<Option<String>>> = Arc::new(Mutex::new(None));
        let mut app = Self {
            device_name_edit: config.device_name.clone(),
            port_edit: config.port.to_string(),
            clipboard_edit: config.clipboard_sync,
            config,
            identity_id,
            peers,
            daemon: None,
            discovered,
            events,
            pairing: None,
            pairing_open: false,
            show_settings: false,
            autostart_installed,
            send_peer: String::new(),
            notifications: Vec::new(),
            update_available: update_available.clone(),
            first_frame: true,
        };
        app.reload();
        app.start_daemon();
        {
            let shared = update_available;
            let events = app.events.clone();
            thread::spawn(move || {
                if let Ok(Some(tag)) = heylink::update::check() {
                    *shared.lock().unwrap() = Some(tag.clone());
                    events
                        .lock()
                        .unwrap()
                        .push(format!("Update available: {tag}"));
                }
            });
        }
        app
    }

    fn push_event(&self, text: impl Into<String>) {
        let mut guard = self.events.lock().unwrap();
        guard.push(text.into());
        if guard.len() > 30 {
            guard.remove(0);
        }
    }

    fn start_daemon(&mut self) {
        if self.daemon.is_some() {
            return;
        }
        let Ok(exe) = std::env::current_exe() else {
            self.push_event("Could not locate the HeyLink executable");
            return;
        };
        match Command::new(exe)
            .arg("--background")
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
        {
            Ok(child) => {
                self.push_event(format!("Bridge started (pid {})", child.id()));
                self.daemon = Some(child);
            }
            Err(err) => self.push_event(format!("Could not start the bridge: {err}")),
        }
    }

    fn stop_daemon(&mut self) {
        if let Some(mut child) = self.daemon.take() {
            let _ = child.kill();
            let _ = child.wait();
            self.push_event("Bridge stopped");
        }
    }

    fn daemon_running(&mut self) -> bool {
        let Some(child) = &mut self.daemon else {
            return false;
        };
        match child.try_wait() {
            Ok(Some(status)) => {
                self.daemon = None;
                self.push_event(format!(
                    "Bridge exited ({status}) - another HeyLink instance may already be running"
                ));
                false
            }
            Ok(None) => true,
            Err(_) => true,
        }
    }

    fn reload(&mut self) {
        self.config = Config::load().unwrap_or_default();
        self.peers = PeerStore::load().map(|store| store.peers).unwrap_or_default();
        self.autostart_installed = autostart::is_installed().unwrap_or(false);
        self.device_name_edit = self.config.device_name.clone();
        self.port_edit = self.config.port.to_string();
        self.clipboard_edit = self.config.clipboard_sync;
        if !self.peers.iter().any(|peer| peer.id == self.send_peer) {
            self.send_peer = self.peers.first().map(|peer| peer.id.clone()).unwrap_or_default();
        }
    }

    fn start_pairing(&mut self) {
        if self.pairing.is_some() {
            return;
        }
        // The pairing listener needs the TCP port, so pause the bridge.
        self.stop_daemon();
        match client::start_pair_qr(None, None) {
            Ok(session) => {
                self.pairing = Some(session);
                self.pairing_open = true;
            }
            Err(err) => {
                self.push_event(format!("Pairing: {err:#}"));
                self.start_daemon();
            }
        }
    }

    fn poll_pairing(&mut self) {
        let event = self.pairing.as_ref().and_then(|p| p.events.try_recv().ok());
        match event {
            Some(PairEvent::Paired { name, id }) => {
                self.push_event(format!("Paired with {name} ({id})"));
                self.pairing = None;
                self.pairing_open = false;
                self.reload();
                self.start_daemon();
            }
            Some(PairEvent::Failed(err)) => {
                self.push_event(format!("Pairing failed: {err}"));
                self.pairing = None;
                self.pairing_open = false;
                self.start_daemon();
            }
            None => {}
        }
    }

    fn cancel_pairing(&mut self) {
        self.pairing = None;
        self.pairing_open = false;
        self.start_daemon();
    }

    fn spawn_send(&self, target: String, paths: Vec<PathBuf>) {
        if target.is_empty() {
            self.push_event("Pair a device first");
            return;
        }
        if paths.is_empty() {
            return;
        }
        let events = self.events.clone();
        thread::spawn(move || {
            events
                .lock()
                .unwrap()
                .push(format!("Sending {} file(s) ...", paths.len()));
            let mut no_pin = |_pin: &str| false;
            let result = client::send_with(paths, &target, &mut no_pin);
            let line = match result {
                Ok(()) => "Files sent".to_string(),
                Err(err) => format!("Send failed: {err:#}"),
            };
            events.lock().unwrap().push(line);
        });
    }

    fn forget(&mut self, peer: &Peer) {
        if let Ok(mut store) = PeerStore::load() {
            store.remove(&peer.id);
            let _ = store.save();
        }
        self.reload();
    }

    fn save_settings(&mut self) {
        self.config.device_name = self.device_name_edit.trim().to_string();
        if let Ok(port) = self.port_edit.trim().parse::<u16>() {
            if port > 0 {
                self.config.port = port;
            }
        }
        self.config.clipboard_sync = self.clipboard_edit;
        match self.config.save() {
            Ok(()) => self.push_event("Settings saved (restart the bridge to apply)"),
            Err(err) => self.push_event(format!("Could not save settings: {err}")),
        }
        self.reload();
    }

    fn toggle_autostart(&mut self) {
        let result = if self.autostart_installed {
            autostart::uninstall()
        } else {
            autostart::install()
        };
        match result {
            Ok(()) => self.push_event(if self.autostart_installed {
                "Autostart removed"
            } else {
                "Autostart installed - the bridge runs at logon without a window"
            }),
            Err(err) => self.push_event(format!("Autostart change failed: {err:#}")),
        }
        self.reload();
    }
}

impl eframe::App for LinkApp {
    fn ui(&mut self, ui: &mut egui::Ui, _frame: &mut eframe::Frame) {
        self.poll_pairing();
        self.notifications = load_notifications();
        let running = self.daemon_running();
        ui.ctx().request_repaint_after(Duration::from_secs(1));
        if self.first_frame {
            self.first_frame = false;
            ui.ctx().send_viewport_cmd(egui::ViewportCommand::Maximized(true));
        }

        let dropped: Vec<PathBuf> = ui.ctx().input(|input| {
            input
                .raw
                .dropped_files
                .iter()
                .map(|file| file.path().to_path_buf())
                .filter(|path| !path.as_os_str().is_empty())
                .collect()
        });
        if !dropped.is_empty() {
            self.spawn_send(self.send_peer.clone(), dropped);
        }

        egui::Panel::top("header").show(ui, |ui| {
            ui.add_space(6.0);
            ui.horizontal(|ui| {
                ui.heading("HeyLink");
                ui.label(format!("v{}", heylink::update::version()));
                ui.label("local-first clipboard and files");
            });
            ui.add_space(6.0);
        });

        egui::CentralPanel::default().show(ui, |ui| {
            ui.horizontal(|ui| {
                let color = if running {
                    egui::Color32::from_rgb(0, 150, 90)
                } else {
                    egui::Color32::GRAY
                };
                ui.colored_label(
                    color,
                    if running { "Bridge: running" } else { "Bridge: stopped" },
                );
                if ui
                    .button(if running { "Stop" } else { "Start" })
                    .clicked()
                {
                    if running {
                        self.stop_daemon();
                    } else {
                        self.start_daemon();
                    }
                }
                if ui.button("Pair a phone").clicked() {
                    self.start_pairing();
                }
            });
            let update = self.update_available.lock().unwrap().clone();
            if let Some(tag) = update {
                ui.horizontal(|ui| {
                    ui.colored_label(
                        egui::Color32::from_rgb(220, 160, 0),
                        format!("Update {tag} available"),
                    );
                    if ui.button("Update now").clicked() {
                        let events = self.events.clone();
                        let shared = self.update_available.clone();
                        thread::spawn(move || {
                            let line = match heylink::update::run(false) {
                                Ok(outcome) if outcome.updated => {
                                    *shared.lock().unwrap() = None;
                                    format!(
                                        "Updated to {} - close and reopen HeyLink",
                                        outcome.latest
                                    )
                                }
                                Ok(outcome) => {
                                    format!("HeyLink is up to date ({})", outcome.latest)
                                }
                                Err(err) => format!("Update failed: {err:#}"),
                            };
                            events.lock().unwrap().push(line);
                        });
                    }
                });
            }
            ui.add_space(2.0);
            ui.label(format!(
                "This PC: {}  ({})",
                self.config.device_name, self.identity_id
            ));
            ui.label(format!(
                "Port {}  ·  clipboard {}",
                self.config.port,
                if self.config.clipboard_sync { "on" } else { "off" }
            ));

            ui.add_space(8.0);
            ui.horizontal(|ui| {
                if ui.button("Settings").clicked() {
                    self.show_settings = !self.show_settings;
                }
                if ui.button("Open received folder").clicked() {
                    let dir = self.config.receive_dir();
                    let _ = std::fs::create_dir_all(&dir);
                    let _ = Command::new("explorer").arg(dir).spawn();
                }
            });

            if self.show_settings {
                ui.separator();
                egui::Grid::new("settings").num_columns(2).spacing([8.0, 6.0]).show(ui, |ui| {
                    ui.label("Device name");
                    ui.text_edit_singleline(&mut self.device_name_edit);
                    ui.end_row();
                    ui.label("Port");
                    ui.text_edit_singleline(&mut self.port_edit);
                    ui.end_row();
                    ui.label("Clipboard sync");
                    ui.checkbox(&mut self.clipboard_edit, "");
                    ui.end_row();
                });
                ui.horizontal(|ui| {
                    if ui.button("Save").clicked() {
                        self.save_settings();
                    }
                    if ui
                        .button(if self.autostart_installed {
                            "Remove autostart"
                        } else {
                            "Start with Windows"
                        })
                        .clicked()
                    {
                        self.toggle_autostart();
                    }
                    if ui.button("Check for updates").clicked() {
                        let events = self.events.clone();
                        thread::spawn(move || {
                            let line = match heylink::update::run(false) {
                                Ok(outcome) if outcome.updated => {
                                    format!("Updated to {} - restart HeyLink", outcome.latest)
                                }
                                Ok(outcome) => {
                                    format!("HeyLink is up to date ({})", outcome.latest)
                                }
                                Err(err) => format!("Update failed: {err:#}"),
                            };
                            events.lock().unwrap().push(line);
                        });
                    }
                });
                ui.separator();
            }

            ui.add_space(8.0);
            ui.heading("Send files");
            if self.peers.is_empty() {
                ui.label("Pair a phone first.");
            } else {
                ui.horizontal(|ui| {
                    let selected = self
                        .peers
                        .iter()
                        .find(|peer| peer.id == self.send_peer)
                        .map(|peer| peer.name.clone())
                        .unwrap_or_else(|| "Choose a device".to_string());
                    let peer_list = self.peers.clone();
                    egui::ComboBox::from_id_salt("send_peer")
                        .selected_text(selected)
                        .show_ui(ui, |ui| {
                            for peer in &peer_list {
                                ui.selectable_value(
                                    &mut self.send_peer,
                                    peer.id.clone(),
                                    &peer.name,
                                );
                            }
                        });
                    if ui.button("Choose files...").clicked() {
                        if let Some(paths) = rfd::FileDialog::new().pick_files() {
                            self.spawn_send(self.send_peer.clone(), paths);
                        }
                    }
                });
                ui.label("Drop files anywhere on this window to send them to the selected device.");
            }

            ui.add_space(8.0);
            ui.heading("Trusted devices");
            if self.peers.is_empty() {
                ui.label("None yet. Pair your phone with the QR code.");
            }
            let peers = self.peers.clone();
            for peer in &peers {
                ui.horizontal(|ui| {
                    ui.label(format!(
                        "{}  ·  {}  ·  {}",
                        peer.name,
                        peer.platform,
                        peer.last_addr.as_deref().unwrap_or("no address yet")
                    ));
                    if ui.button("Send file").clicked() {
                        self.send_peer = peer.id.clone();
                        if let Some(paths) = rfd::FileDialog::new().pick_files() {
                            self.spawn_send(self.send_peer.clone(), paths);
                        }
                    }
                    if ui.button("Forget").clicked() {
                        self.forget(peer);
                    }
                });
            }

            ui.add_space(8.0);
            ui.heading("Nearby devices");
            let discovered = self.discovered.lock().unwrap().clone();
            if discovered.is_empty() {
                ui.label("Nothing seen yet (same network required).");
            }
            for device in &discovered {
                ui.label(format!(
                    "{}  ·  {}  ·  {}{}",
                    device.name,
                    device.platform,
                    device.addr,
                    if device.pairing { "  [pairing open]" } else { "" }
                ));
            }

            ui.add_space(8.0);
            ui.horizontal(|ui| {
                ui.heading("Phone notifications");
                if ui.button("Clear").clicked() {
                    let _ = std::fs::remove_file(heylink::config::notifications_path());
                    self.notifications.clear();
                }
            });
            if self.notifications.is_empty() {
                ui.label("Nothing yet. Enable notification access in the Android app.");
            }
            egui::ScrollArea::vertical()
                .id_salt("notifications")
                .max_height(150.0)
                .show(ui, |ui| {
                    for note in &self.notifications {
                        ui.label(
                            egui::RichText::new(format!("{} · {}", note.app, note.title)).strong(),
                        );
                        if !note.text.is_empty() {
                            ui.label(&note.text);
                        }
                    }
                });

            ui.add_space(8.0);
            ui.heading("Activity");
            egui::ScrollArea::vertical()
                .id_salt("activity")
                .max_height(150.0)
                .stick_to_bottom(true)
                .show(ui, |ui| {
                    for line in self.events.lock().unwrap().iter() {
                        ui.label(line);
                    }
                });
        });

        if self.pairing_open {
            let mut open = true;
            let mut cancel = false;
            if let Some(session) = &self.pairing {
                let uri = session.uri.clone();
                egui::Window::new("Pair a phone")
                    .collapsible(false)
                    .resizable(false)
                    .open(&mut open)
                    .show(ui.ctx(), |ui| {
                        draw_qr(ui, &uri);
                        ui.add_space(6.0);
                        ui.label("Scan this with the HeyLink app on your phone:");
                        ui.add(egui::Label::new(egui::RichText::new(&uri).monospace()).wrap());
                        if ui.button("Copy link").clicked() {
                            ui.ctx().copy_text(uri.clone());
                        }
                        if ui.button("Cancel").clicked() {
                            cancel = true;
                        }
                    });
            }
            if cancel || !open {
                self.cancel_pairing();
            }
        }
    }
}

fn draw_qr(ui: &mut egui::Ui, data: &str) {
    let Ok((width, modules)) = qr::modules(data) else {
        ui.colored_label(egui::Color32::RED, "Could not create the QR code");
        return;
    };
    let quiet = 4usize;
    let total = (width + quiet * 2) as f32;
    let cell = (300.0 / total).floor().max(1.0);
    let size = total * cell;
    let (rect, _) = ui.allocate_exact_size(egui::Vec2::splat(size), egui::Sense::hover());
    let painter = ui.painter();
    painter.rect_filled(rect, 0.0, egui::Color32::WHITE);
    for y in 0..width {
        for x in 0..width {
            if modules[y * width + x] {
                let pos = rect.min
                    + egui::vec2((x + quiet) as f32 * cell, (y + quiet) as f32 * cell);
                painter.rect_filled(
                    egui::Rect::from_min_size(pos, egui::Vec2::splat(cell)),
                    0.0,
                    egui::Color32::BLACK,
                );
            }
        }
    }
}

#[derive(Clone)]
struct PhoneNotification {
    app: String,
    title: String,
    text: String,
}

fn load_notifications() -> Vec<PhoneNotification> {
    let Ok(content) = std::fs::read_to_string(heylink::config::notifications_path()) else {
        return Vec::new();
    };
    let mut list: Vec<PhoneNotification> = content
        .lines()
        .filter_map(|line| {
            let value: serde_json::Value = serde_json::from_str(line).ok()?;
            Some(PhoneNotification {
                app: value["app"].as_str().unwrap_or("phone").to_string(),
                title: value["title"].as_str().unwrap_or("").to_string(),
                text: value["text"].as_str().unwrap_or("").to_string(),
            })
        })
        .collect();
    list.reverse();
    list.truncate(20);
    list
}
