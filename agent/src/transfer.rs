use anyhow::{bail, Context, Result};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::{
    fs::{self, File, OpenOptions},
    io::{Read, Seek, SeekFrom, Write},
    path::{Path, PathBuf},
    sync::mpsc::Sender,
};

use crate::{
    util,
    wire::{FrameReader, FrameWriter, TYPE_BINARY, TYPE_JSON},
};

pub const CHUNK_SIZE: usize = 256 * 1024;

pub fn sha256_file(path: &Path) -> Result<String> {
    let mut file = File::open(path)?;
    let mut hasher = Sha256::new();
    let mut buf = [0u8; 64 * 1024];
    loop {
        let n = file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    Ok(hex::encode(hasher.finalize()))
}

/// Normalises a peer-supplied relative name. Rejects absolute paths, drive
/// letters, `..` and other escapes.
pub fn sanitize_relative(name: &str) -> Result<PathBuf> {
    let cleaned = name.replace('\\', "/");
    let mut out = PathBuf::new();
    for part in cleaned.split('/') {
        if part.is_empty() || part == "." {
            continue;
        }
        if part == ".." || part.contains(':') {
            bail!("unsafe path from peer: {name}");
        }
        if is_reserved_windows_name(part) {
            bail!("reserved file name from peer: {part}");
        }
        out.push(part);
    }
    if out.as_os_str().is_empty() {
        bail!("empty file name");
    }
    Ok(out)
}

fn is_reserved_windows_name(part: &str) -> bool {
    let stem = part.split('.').next().unwrap_or(part).to_ascii_uppercase();
    matches!(
        stem.as_str(),
        "CON" | "PRN" | "AUX" | "NUL"
            | "COM1" | "COM2" | "COM3" | "COM4" | "COM5" | "COM6" | "COM7" | "COM8" | "COM9"
            | "LPT1" | "LPT2" | "LPT3" | "LPT4" | "LPT5" | "LPT6" | "LPT7" | "LPT8" | "LPT9"
    )
}

fn unique_path(dir: &Path, rel: &Path) -> PathBuf {
    let candidate = dir.join(rel);
    if !candidate.exists() {
        return candidate;
    }
    let stem = rel
        .file_stem()
        .map(|s| s.to_string_lossy().to_string())
        .unwrap_or_else(|| "file".to_string());
    let ext = rel
        .extension()
        .map(|e| format!(".{}", e.to_string_lossy()))
        .unwrap_or_default();
    for n in 1..10_000 {
        let candidate = dir.join(rel.with_file_name(format!("{stem} ({n}){ext}")));
        if !candidate.exists() {
            return candidate;
        }
    }
    dir.join(rel)
}

pub fn mime_for(name: &str) -> &'static str {
    let ext = Path::new(name)
        .extension()
        .and_then(|e| e.to_str())
        .map(|e| e.to_ascii_lowercase())
        .unwrap_or_default();
    match ext.as_str() {
        "txt" | "md" | "log" => "text/plain",
        "json" => "application/json",
        "pdf" => "application/pdf",
        "png" => "image/png",
        "jpg" | "jpeg" => "image/jpeg",
        "gif" => "image/gif",
        "webp" => "image/webp",
        "mp4" => "video/mp4",
        "mp3" => "audio/mpeg",
        "zip" => "application/zip",
        "apk" => "application/vnd.android.package-archive",
        _ => "application/octet-stream",
    }
}

/// Expands files and directories into (absolute path, relative send name).
pub fn collect_files(root: &Path) -> Result<Vec<(PathBuf, String)>> {
    if root.is_file() {
        let name = root
            .file_name()
            .map(|s| s.to_string_lossy().to_string())
            .unwrap_or_else(|| "file".to_string());
        return Ok(vec![(root.to_path_buf(), name)]);
    }
    if root.is_dir() {
        let base = root.parent().unwrap_or(root);
        let mut out = Vec::new();
        walk(root, base, &mut out)?;
        out.sort();
        return Ok(out);
    }
    bail!("{} is not a file or directory", root.display())
}

fn walk(dir: &Path, base: &Path, out: &mut Vec<(PathBuf, String)>) -> Result<()> {
    for entry in fs::read_dir(dir)? {
        let entry = entry?;
        let path = entry.path();
        if path.is_dir() {
            walk(&path, base, out)?;
        } else if path.is_file() {
            let rel = path
                .strip_prefix(base)
                .unwrap_or(&path)
                .to_string_lossy()
                .replace('\\', "/");
            out.push((path, rel));
        }
    }
    Ok(())
}

pub fn send_file(
    writer: &mut FrameWriter,
    reader: &mut FrameReader,
    path: &Path,
    name: &str,
) -> Result<()> {
    let size = fs::metadata(path)?.len();
    let hash = sha256_file(path)?;
    let xfer = util::random_hex(16);
    println!(
        "offering {name} ({}) ...",
        util::human_bytes(size)
    );
    writer.write_json(&json!({
        "t": "file-offer",
        "xfer": xfer,
        "name": name,
        "size": size,
        "sha256": hash,
        "mime": mime_for(name),
    }))?;

    let offset;
    loop {
        let msg = reader.read_json()?;
        match msg["t"].as_str().unwrap_or("") {
            "file-accept" if msg["xfer"].as_str() == Some(xfer.as_str()) => {
                offset = msg["offset"].as_u64().unwrap_or(0);
                if offset > size {
                    bail!("peer asked for an invalid offset");
                }
                break;
            }
            "file-reject" if msg["xfer"].as_str() == Some(xfer.as_str()) => {
                bail!(
                    "peer rejected {name}: {}",
                    msg["reason"].as_str().unwrap_or("no reason")
                );
            }
            "error" => bail!("peer error: {}", msg),
            "ping" => writer.write_json(&json!({"t": "pong", "ts": msg["ts"].clone()}))?,
            _ => {}
        }
    }

    let mut file = File::open(path)?;
    file.seek(SeekFrom::Start(offset))?;
    let mut buf = vec![0u8; CHUNK_SIZE];
    let mut position = offset;
    let mut next_report = offset + 8 * 1024 * 1024;
    loop {
        let n = file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        writer.write_binary(
            &json!({"t": "file-data", "xfer": xfer, "offset": position}),
            &buf[..n],
        )?;
        position += n as u64;
        if position >= next_report {
            println!(
                "  {name}: {} / {}",
                util::human_bytes(position),
                util::human_bytes(size)
            );
            next_report += 8 * 1024 * 1024;
        }
    }
    writer.write_json(&json!({"t": "file-done", "xfer": xfer, "sha256": hash}))?;

    loop {
        let msg = reader.read_json()?;
        match msg["t"].as_str().unwrap_or("") {
            "file-complete" if msg["xfer"].as_str() == Some(xfer.as_str()) => {
                println!(
                    "delivered {name} -> {}",
                    msg["path"].as_str().unwrap_or("peer")
                );
                return Ok(());
            }
            "file-error" if msg["xfer"].as_str() == Some(xfer.as_str()) => {
                bail!(
                    "peer failed to store {name}: {}",
                    msg["message"].as_str().unwrap_or("unknown error")
                );
            }
            "error" => bail!("peer error: {}", msg),
            "ping" => writer.write_json(&json!({"t": "pong", "ts": msg["ts"].clone()}))?,
            _ => {}
        }
    }
}

pub struct ReceiveContext {
    pub dest_dir: PathBuf,
    pub parts_dir: PathBuf,
}

pub fn receive_file(
    reader: &mut FrameReader,
    tx: &Sender<Value>,
    offer: &Value,
    ctx: &ReceiveContext,
) -> Result<()> {
    let xfer = offer["xfer"].as_str().unwrap_or("").to_string();
    let result = receive_file_inner(reader, tx, offer, ctx);
    if let Err(err) = &result {
        let _ = tx.send(json!({
            "t": "file-error",
            "xfer": xfer,
            "message": err.to_string(),
        }));
    }
    result
}

fn receive_file_inner(
    reader: &mut FrameReader,
    tx: &Sender<Value>,
    offer: &Value,
    ctx: &ReceiveContext,
) -> Result<()> {
    let xfer = offer["xfer"].as_str().context("file-offer.xfer")?.to_string();
    let name = offer["name"].as_str().unwrap_or("file").to_string();
    let size = offer["size"].as_u64().unwrap_or(0);
    let hash = offer["sha256"].as_str().unwrap_or("").to_string();
    let rel = sanitize_relative(&name)?;

    fs::create_dir_all(&ctx.parts_dir)?;
    let part_key = if hash.is_empty() { xfer.clone() } else { hash.clone() };
    let part_path = ctx.parts_dir.join(format!("{part_key}.part"));

    let existing = fs::metadata(&part_path).map(|m| m.len()).unwrap_or(0);
    let offset = if existing <= size { existing } else { 0 };
    let mut file = OpenOptions::new()
        .create(true)
        .read(true)
        .write(true)
        .truncate(false)
        .open(&part_path)?;
    file.set_len(offset)?;
    file.seek(SeekFrom::Start(offset))?;

    tx.send(json!({"t": "file-accept", "xfer": xfer, "offset": offset}))?;
    println!(
        "receiving {name} ({}){}",
        util::human_bytes(size),
        if offset > 0 {
            format!(" resuming at {}", util::human_bytes(offset))
        } else {
            String::new()
        }
    );

    let mut expected = offset;
    loop {
        let frame = reader.read_frame()?;
        match frame.ftype {
            TYPE_BINARY => {
                if frame.payload.is_empty() {
                    bail!("empty binary frame");
                }
                let header_len = frame.payload[0] as usize;
                if frame.payload.len() < 1 + header_len {
                    bail!("truncated binary frame");
                }
                let header: Value = serde_json::from_slice(&frame.payload[1..1 + header_len])?;
                if header["xfer"].as_str() != Some(xfer.as_str()) {
                    bail!("chunk for a different transfer");
                }
                if header["offset"].as_u64().unwrap_or(u64::MAX) != expected {
                    bail!("out-of-order chunk");
                }
                let data = &frame.payload[1 + header_len..];
                if expected + data.len() as u64 > size {
                    bail!("peer sent more data than offered");
                }
                file.write_all(data)?;
                expected += data.len() as u64;
            }
            TYPE_JSON => {
                let msg: Value = serde_json::from_slice(&frame.payload)?;
                match msg["t"].as_str().unwrap_or("") {
                    "file-done" => break,
                    "ping" => {
                        tx.send(json!({"t": "pong", "ts": msg["ts"].clone()}))?;
                    }
                    "bye" => bail!("peer closed the connection"),
                    "error" => bail!("peer error: {msg}"),
                    _ => {}
                }
            }
            other => bail!("unexpected frame type {other}"),
        }
    }

    file.flush()?;
    file.sync_all()?;
    drop(file);

    if expected != size {
        bail!("incomplete file: got {expected} of {size} bytes");
    }
    if !hash.is_empty() {
        let actual = sha256_file(&part_path)?;
        if actual != hash {
            fs::remove_file(&part_path).ok();
            bail!("checksum mismatch (file was corrupted)");
        }
    }

    let dest = unique_path(&ctx.dest_dir, &rel);
    if let Some(parent) = dest.parent() {
        fs::create_dir_all(parent)?;
    }
    fs::rename(&part_path, &dest)
        .with_context(|| format!("moving into {}", dest.display()))?;
    tx.send(json!({
        "t": "file-complete",
        "xfer": xfer,
        "path": dest.display().to_string(),
    }))?;
    println!("received {name} -> {}", dest.display());
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sanitizes_peer_names() {
        assert_eq!(
            sanitize_relative("a/b.txt").unwrap(),
            PathBuf::from("a").join("b.txt")
        );
        assert!(sanitize_relative("../evil").is_err());
        assert!(sanitize_relative("..\\..\\evil").is_err());
        assert!(sanitize_relative("C:\\evil").is_err());
        assert!(sanitize_relative("CON").is_err());
        assert!(sanitize_relative("").is_err());
        assert!(sanitize_relative("ok/../../evil").is_err());
    }

    #[test]
    fn avoids_name_collisions() {
        let dir = std::env::temp_dir().join(format!("heylink-unique-{}", util::random_hex(4)));
        fs::create_dir_all(&dir).unwrap();
        fs::write(dir.join("a.txt"), b"x").unwrap();
        let candidate = unique_path(&dir, Path::new("a.txt"));
        assert_eq!(candidate.file_name().unwrap(), "a (1).txt");
        fs::remove_dir_all(&dir).unwrap();
    }
}
