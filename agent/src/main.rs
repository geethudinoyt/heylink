use clap::{Parser, Subcommand};
use heylink::{autostart, client, config, daemon, update, wifi};
use std::path::PathBuf;

#[derive(Parser)]
#[command(
    name = "heylink",
    version,
    about = "Local-first clipboard and file bridge between Windows and Android"
)]
struct Cli {
    #[command(subcommand)]
    command: Command,
}

#[derive(Subcommand)]
enum Command {
    /// Create this device's identity and default settings.
    Init,
    /// One-time setup and the next steps to run.
    Setup,
    /// Run the daemon: receive files, sync clipboard, answer discovery.
    Serve {
        #[arg(long)]
        port: Option<u16>,
        #[arg(long)]
        no_clipboard: bool,
        #[arg(long)]
        no_discovery: bool,
    },
    /// Pair with a phone or another PC.
    Pair {
        #[arg(long)]
        addr: Option<String>,
        #[arg(long)]
        device: Option<String>,
        /// Wait for the other device to connect instead of connecting.
        #[arg(long)]
        listen: bool,
        /// Show a one-time QR code and pair with a phone that scans it.
        #[arg(long)]
        qr: bool,
        /// Address to put in the QR code (default: detected local IP).
        #[arg(long)]
        ip: Option<String>,
        /// Draw the QR code with ASCII characters for old terminals.
        #[arg(long)]
        ascii: bool,
        /// Port to listen on with --listen/--qr (default from config).
        #[arg(long)]
        port: Option<u16>,
        /// Skip the interactive confirmation (testing only).
        #[arg(long)]
        yes: bool,
    },
    /// Send files or folders to a paired device.
    Send {
        #[arg(required = true)]
        paths: Vec<PathBuf>,
        #[arg(long)]
        to: String,
    },
    /// Send a text snippet.
    Text {
        #[arg(long)]
        to: String,
        text: String,
    },
    /// Show trusted and discovered devices.
    Devices,
    /// Manage trusted devices.
    Peers {
        #[command(subcommand)]
        command: PeerCommand,
    },
    /// Clipboard sync settings.
    Clipboard {
        #[command(subcommand)]
        command: ClipboardCommand,
    },
    /// Read or change settings.
    Config {
        #[command(subcommand)]
        command: ConfigCommand,
    },
    /// Start HeyLink automatically at logon.
    Autostart {
        #[command(subcommand)]
        command: AutostartCommand,
    },
    /// Show identity, settings and autostart state.
    Status,
    /// Add Windows Firewall rules for the HeyLink ports (needs admin).
    Firewall,
    /// Check for or install updates from the GitHub release.
    Update {
        /// Only check, do not download.
        #[arg(long)]
        check: bool,
        /// Reinstall even if the version is the same.
        #[arg(long)]
        force: bool,
    },
    /// Join the phone's hotspot or Wi-Fi Direct network (Windows).
    Wifi {
        #[command(subcommand)]
        command: WifiCommand,
    },
}

#[derive(Subcommand)]
enum WifiCommand {
    Join {
        #[arg(long)]
        ssid: String,
        #[arg(long)]
        password: String,
        /// Only print the Windows Wi-Fi profile, do not join.
        #[arg(long)]
        dry_run: bool,
    },
}

#[derive(Subcommand)]
enum PeerCommand {
    List,
    Forget { peer: String },
}

#[derive(Subcommand)]
enum ClipboardCommand {
    Status,
    On,
    Off,
}

#[derive(Subcommand)]
enum ConfigCommand {
    List,
    Get { key: String },
    Set { key: String, value: String },
}

#[derive(Subcommand)]
enum AutostartCommand {
    Install,
    Uninstall,
    Status,
}

fn main() -> anyhow::Result<()> {
    update::cleanup_old_files();
    match Cli::parse().command {
        Command::Init => client::init(),
        Command::Setup => client::setup(),
        Command::Serve {
            port,
            no_clipboard,
            no_discovery,
        } => daemon::run(port, no_clipboard, no_discovery),
        Command::Pair {
            addr,
            device,
            listen,
            qr,
            ip,
            ascii,
            port,
            yes,
        } => {
            if qr {
                client::pair_qr(port, ip, ascii)
            } else if listen {
                client::pair_listen(port, yes)
            } else {
                client::pair(addr, device, yes)
            }
        }
        Command::Send { paths, to } => client::send(paths, &to),
        Command::Text { to, text } => client::text_message(&to, &text),
        Command::Devices => client::devices(),
        Command::Peers { command } => match command {
            PeerCommand::List => client::peers_list(),
            PeerCommand::Forget { peer } => client::peers_forget(&peer),
        },
        Command::Clipboard { command } => match command {
            ClipboardCommand::Status => client::clipboard_status(),
            ClipboardCommand::On => client::clipboard_set(true),
            ClipboardCommand::Off => client::clipboard_set(false),
        },
        Command::Config { command } => match command {
            ConfigCommand::List => client::config_list(),
            ConfigCommand::Get { key } => client::config_get(&key),
            ConfigCommand::Set { key, value } => client::config_set(&key, &value),
        },
        Command::Autostart { command } => match command {
            AutostartCommand::Install => autostart::install(),
            AutostartCommand::Uninstall => autostart::uninstall(),
            AutostartCommand::Status => {
                if autostart::is_installed()? {
                    println!("installed");
                } else {
                    println!("not installed");
                }
                Ok(())
            }
        },
        Command::Status => client::status(),
        Command::Firewall => {
            let port = config::Config::load()?.port;
            autostart::firewall(port)
        }
        Command::Wifi { command } => match command {
            WifiCommand::Join {
                ssid,
                password,
                dry_run,
            } => wifi::join(&ssid, &password, dry_run),
        },
        Command::Update { check, force } => update::run_cli(check, force),
    }
}
