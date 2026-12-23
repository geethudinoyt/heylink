use anyhow::Result;
#[cfg(windows)]
use anyhow::{bail, Context};
#[cfg(windows)]
use std::{fs, process::Command};

#[cfg(windows)]
use crate::config;

#[cfg(windows)]
fn xml_escape(value: &str) -> String {
    value
        .replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
        .replace('"', "&quot;")
        .replace('\'', "&apos;")
}

/// Joins a Wi-Fi network (the phone's hotspot or Wi-Fi Direct group) by
/// creating a WLAN profile and connecting to it.
pub fn join(ssid: &str, password: &str, dry_run: bool) -> Result<()> {
    #[cfg(not(windows))]
    {
        let _ = (ssid, password, dry_run);
        anyhow::bail!("joining Wi-Fi is implemented for Windows in this build");
    }

    #[cfg(windows)]
    {
        let ssid = ssid.trim();
        if ssid.is_empty() {
            bail!("--ssid is required");
        }
        if password.len() < 8 {
            bail!("a WPA password is at least 8 characters");
        }

        let profile = format!(
            r#"<?xml version="1.0"?>
<WLANProfile xmlns="http://www.microsoft.com/networking/WLAN/profile/v1">
  <name>{ssid}</name>
  <SSIDConfig>
    <SSID>
      <name>{ssid}</name>
    </SSID>
  </SSIDConfig>
  <connectionType>ESS</connectionType>
  <connectionMode>manual</connectionMode>
  <MSM>
    <security>
      <authEncryption>
        <authentication>WPA2PSK</authentication>
        <encryption>AES</encryption>
        <useOneX>false</useOneX>
      </authEncryption>
      <sharedKey>
        <keyType>passPhrase</keyType>
        <protected>false</protected>
        <keyMaterial>{password}</keyMaterial>
      </sharedKey>
    </security>
  </MSM>
</WLANProfile>
"#,
            ssid = xml_escape(ssid),
            password = xml_escape(password)
        );

        let path = config::ensure_home()?.join("wifi-join.xml");
        if dry_run {
            println!("profile would be written to {}", path.display());
            println!("{profile}");
            return Ok(());
        }

        fs::write(&path, &profile).with_context(|| format!("writing {}", path.display()))?;
        let add = Command::new("netsh")
            .args([
                "wlan",
                "add",
                "profile",
                &path.to_string_lossy(),
                "user=current",
            ])
            .status()?;
        if !add.success() {
            bail!("netsh could not add the Wi-Fi profile");
        }
        let connect = Command::new("netsh")
            .args(["wlan", "connect", "name", ssid, "ssid", ssid])
            .status()?;
        if !connect.success() {
            bail!("netsh could not connect to {ssid}");
        }
        println!("joined {ssid}");
        println!("looking for HeyLink devices (5s) ...");
        match crate::discovery::discover_for(std::time::Duration::from_secs(5), "") {
            Ok(found) if found.is_empty() => {
                println!("no device answered; run `heylink devices` once the phone app is running");
            }
            Ok(found) => {
                for device in found {
                    println!("  {}  {}  {}", device.name, device.addr, device.id);
                }
                println!("pair with: heylink pair --addr <address>");
            }
            Err(err) => println!("discovery unavailable: {err}"),
        }
        Ok(())
    }
}
