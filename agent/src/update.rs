use anyhow::{bail, Context, Result};
use serde_json::Value;
use std::{
    fs,
    path::{Path, PathBuf},
    process::Command,
};

pub const REPO: &str = "geethudinoyt/heylink";
pub const VERSION: &str = env!("CARGO_PKG_VERSION");

pub fn version() -> &'static str {
    VERSION
}

fn http_text(url: &str) -> Result<String> {
    let output = Command::new("curl")
        .args(["-fsSL", "--max-time", "30", "-A", "heylink-updater", url])
        .output()
        .context("running curl (it ships with Windows 10/11)")?;
    if !output.status.success() {
        bail!("request failed ({}): {url}", output.status);
    }
    Ok(String::from_utf8_lossy(&output.stdout).to_string())
}

fn http_file(url: &str, dest: &Path) -> Result<()> {
    if let Some(parent) = dest.parent() {
        fs::create_dir_all(parent)?;
    }
    let dest = dest.to_string_lossy().to_string();
    let status = Command::new("curl")
        .args([
            "-fsSL",
            "--max-time",
            "300",
            "-A",
            "heylink-updater",
            "-o",
            &dest,
            url,
        ])
        .status()
        .context("running curl")?;
    if !status.success() {
        bail!("download failed ({status}): {url}");
    }
    Ok(())
}

fn parse_version(text: &str) -> Vec<u64> {
    text.trim()
        .trim_start_matches('v')
        .split('.')
        .map(|part| part.parse().unwrap_or(0))
        .collect()
}

pub fn is_newer(latest: &str, current: &str) -> bool {
    let a = parse_version(latest);
    let b = parse_version(current);
    for i in 0..a.len().max(b.len()) {
        let x = a.get(i).copied().unwrap_or(0);
        let y = b.get(i).copied().unwrap_or(0);
        if x != y {
            return x > y;
        }
    }
    false
}

pub struct ReleaseInfo {
    pub tag: String,
    pub assets: Vec<(String, String)>,
}

pub fn latest_release() -> Result<ReleaseInfo> {
    let text = http_text(&format!(
        "https://api.github.com/repos/{REPO}/releases/latest"
    ))?;
    let value: Value = serde_json::from_str(&text)?;
    let tag = value["tag_name"]
        .as_str()
        .context("release has no tag_name")?
        .to_string();
    let assets = value["assets"]
        .as_array()
        .map(|items| {
            items
                .iter()
                .filter_map(|asset| {
                    Some((
                        asset["name"].as_str()?.to_string(),
                        asset["browser_download_url"].as_str()?.to_string(),
                    ))
                })
                .collect()
        })
        .unwrap_or_default();
    Ok(ReleaseInfo { tag, assets })
}

/// Returns the newer version tag, or None when up to date.
pub fn check() -> Result<Option<String>> {
    let release = latest_release()?;
    Ok(if is_newer(&release.tag, VERSION) {
        Some(release.tag)
    } else {
        None
    })
}

pub struct UpdateOutcome {
    pub latest: String,
    pub updated: bool,
    pub files: Vec<String>,
}

fn replace_file(new_file: &Path, target: &Path) -> Result<()> {
    // Windows cannot overwrite a running exe, but it can rename it, which
    // frees the original name for the new binary.
    let old = target.with_extension("old.exe");
    let _ = fs::remove_file(&old);
    if target.exists() {
        fs::rename(target, &old)
            .with_context(|| format!("replacing {}", target.display()))?;
    }
    fs::copy(new_file, target).with_context(|| format!("writing {}", target.display()))?;
    Ok(())
}

/// Removes leftovers from a previous self-update. Call once at startup.
pub fn cleanup_old_files() {
    let Ok(current) = std::env::current_exe() else {
        return;
    };
    let Some(dir) = current.parent() else {
        return;
    };
    for name in ["heylink.old.exe", "heylink-gui.old.exe"] {
        let _ = fs::remove_file(dir.join(name));
    }
}

pub fn run(force: bool) -> Result<UpdateOutcome> {
    let release = latest_release()?;
    let same_version = parse_version(&release.tag) == parse_version(VERSION);
    if !is_newer(&release.tag, VERSION) && !same_version {
        bail!(
            "the latest GitHub release is {} but you have {}; refusing to downgrade",
            release.tag,
            VERSION
        );
    }
    if !force && !is_newer(&release.tag, VERSION) {
        return Ok(UpdateOutcome {
            latest: release.tag,
            updated: false,
            files: Vec::new(),
        });
    }

    let current = std::env::current_exe()?;
    let dir: PathBuf = current
        .parent()
        .context("cannot find the install directory")?
        .to_path_buf();
    let staging = crate::config::ensure_home()?.join("updates");
    fs::create_dir_all(&staging)?;

    let mut files = Vec::new();
    for asset in ["heylink.exe", "heylink-gui.exe"] {
        let Some((_, url)) = release.assets.iter().find(|(name, _)| name == asset) else {
            continue;
        };
        let target = dir.join(asset);
        if !target.exists() {
            continue;
        }
        let downloaded = staging.join(asset);
        http_file(url, &downloaded)?;
        replace_file(&downloaded, &target)?;
        files.push(asset.to_string());
    }

    if files.is_empty() {
        bail!("the release does not contain heylink.exe/heylink-gui.exe");
    }
    Ok(UpdateOutcome {
        latest: release.tag,
        updated: true,
        files,
    })
}

pub fn run_cli(check_only: bool, force: bool) -> Result<()> {
    if check_only {
        match check()? {
            Some(tag) => println!("Update available: {tag} (installed: {VERSION})"),
            None => println!("HeyLink {VERSION} is up to date"),
        }
        return Ok(());
    }
    let outcome = run(force)?;
    if outcome.updated {
        println!(
            "Updated to {} ({}). Restart HeyLink to use it.",
            outcome.latest,
            outcome.files.join(", ")
        );
    } else {
        println!("HeyLink {VERSION} is up to date (latest: {})", outcome.latest);
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn version_comparison() {
        assert!(is_newer("v0.4.0", "0.3.1"));
        assert!(is_newer("v0.10.0", "0.9.9"));
        assert!(!is_newer("v0.3.0", "0.3.0"));
        assert!(!is_newer("v0.2.9", "0.3.0"));
    }
}
