use anyhow::Result;
#[cfg(windows)]
use anyhow::{bail, Context};
#[cfg(windows)]
use std::{
    fs,
    path::{Path, PathBuf},
    process::Command,
};

const TASK_NAME: &str = "HeyLink";

#[cfg(windows)]
fn autostart_args(exe: &Path) -> &'static str {
    if exe
        .file_name()
        .map(|name| name.to_string_lossy().to_lowercase().contains("gui"))
        .unwrap_or(false)
    {
        "--background"
    } else {
        "serve"
    }
}

#[cfg(windows)]
fn install_task(exe: &Path) -> Result<()> {
    let action = format!(
        "powershell -WindowStyle Hidden -NoProfile -Command \"& '{}' {}\"",
        exe.display(),
        autostart_args(exe)
    );
    let status = Command::new("schtasks")
        .args([
            "/Create",
            "/TN",
            TASK_NAME,
            "/SC",
            "ONLOGON",
            "/RL",
            "LIMITED",
            "/F",
            "/TR",
            &action,
        ])
        .status()?;
    if !status.success() {
        bail!("schtasks failed ({status})");
    }
    Ok(())
}

#[cfg(windows)]
fn startup_dir() -> Result<PathBuf> {
    let appdata = std::env::var("APPDATA").context("APPDATA is not set")?;
    Ok(PathBuf::from(appdata)
        .join("Microsoft\\Windows\\Start Menu\\Programs\\Startup"))
}

#[cfg(windows)]
fn startup_launcher() -> Result<PathBuf> {
    Ok(startup_dir()?.join("HeyLink.vbs"))
}

#[cfg(windows)]
fn install_startup_launcher(exe: &Path) -> Result<()> {
    let dir = startup_dir()?;
    fs::create_dir_all(&dir)?;
    let command = format!("\"{}\" {}", exe.display(), autostart_args(exe));
    let escaped = command.replace('"', "\"\"");
    let script = format!(
        "Set shell = CreateObject(\"WScript.Shell\")\r\nshell.Run \"{escaped}\", 0, False\r\n"
    );
    fs::write(startup_launcher()?, script)?;
    Ok(())
}

#[cfg(windows)]
pub fn install() -> Result<()> {
    let exe = std::env::current_exe()?;
    if install_task(&exe).is_ok() {
        println!("autostart installed: Task Scheduler task '{TASK_NAME}' runs at logon");
        return Ok(());
    }
    // No admin rights: a hidden launcher in the per-user Startup folder works
    // just as well and needs no elevation.
    install_startup_launcher(&exe)?;
    println!("autostart installed: hidden launcher in the Startup folder");
    Ok(())
}

#[cfg(windows)]
pub fn uninstall() -> Result<()> {
    let task_removed = Command::new("schtasks")
        .args(["/Delete", "/TN", TASK_NAME, "/F"])
        .status()
        .map(|status| status.success())
        .unwrap_or(false);
    let launcher = startup_launcher().ok();
    let launcher_removed = if let Some(path) = launcher.as_ref() {
        if path.exists() {
            fs::remove_file(path)?;
            true
        } else {
            false
        }
    } else {
        false
    };
    if !task_removed && !launcher_removed {
        bail!("autostart is not installed");
    }
    println!("autostart removed");
    Ok(())
}

#[cfg(windows)]
pub fn is_installed() -> Result<bool> {
    let task = Command::new("schtasks")
        .args(["/Query", "/TN", TASK_NAME])
        .output()
        .map(|output| output.status.success())
        .unwrap_or(false);
    if task {
        return Ok(true);
    }
    Ok(startup_launcher().map(|path| path.exists()).unwrap_or(false))
}

#[cfg(not(windows))]
pub fn install() -> Result<()> {
    anyhow::bail!("autostart install is implemented for Windows in this build")
}

#[cfg(not(windows))]
pub fn uninstall() -> Result<()> {
    anyhow::bail!("autostart uninstall is implemented for Windows in this build")
}

#[cfg(not(windows))]
pub fn is_installed() -> Result<bool> {
    Ok(false)
}

#[cfg(windows)]
pub fn firewall(port: u16) -> Result<()> {
    let rules = [
        ("HeyLink TCP", "TCP", port.to_string()),
        ("HeyLink UDP", "UDP", "47821".to_string()),
    ];
    for (name, protocol, local_port) in rules {
        let status = Command::new("netsh")
            .args([
                "advfirewall",
                "firewall",
                "add",
                "rule",
                &format!("name={name}"),
                "dir=in",
                "action=allow",
                &format!("protocol={protocol}"),
                &format!("localport={local_port}"),
            ])
            .status()?;
        if status.success() {
            println!("added firewall rule '{name}' ({protocol} {local_port})");
        } else {
            println!("could not add '{name}' - run this terminal as administrator");
        }
    }
    Ok(())
}

#[cfg(not(windows))]
pub fn firewall(_port: u16) -> Result<()> {
    anyhow::bail!("firewall rules are implemented for Windows in this build")
}
