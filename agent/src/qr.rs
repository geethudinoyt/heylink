use anyhow::{anyhow, Result};

/// Returns the QR matrix as (width, row-major dark modules).
pub fn modules(data: &str) -> Result<(usize, Vec<bool>)> {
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

fn dark(modules: &[bool], width: usize, quiet: usize, x: usize, y: usize) -> bool {
    if x < quiet || y < quiet || x >= width + quiet || y >= width + quiet {
        return false;
    }
    modules[(y - quiet) * width + (x - quiet)]
}

/// Half-block rendering for terminals (two module rows per text line).
pub fn render_unicode(data: &str) -> Result<String> {
    let (width, modules) = modules(data)?;
    let quiet = 4usize;
    let total = width + quiet * 2;
    let mut out = String::new();
    // Black modules on a white background, whatever the terminal theme is.
    out.push_str("\x1b[30;47m");
    let mut y = 0;
    while y < total {
        for x in 0..total {
            let top = dark(&modules, width, quiet, x, y);
            let bottom = dark(&modules, width, quiet, x, y + 1);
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

/// Two characters per module, for terminals without Unicode block support.
pub fn render_ascii(data: &str) -> Result<String> {
    let (width, modules) = modules(data)?;
    let quiet = 4usize;
    let total = width + quiet * 2;
    let mut out = String::new();
    out.push_str("\x1b[30;47m");
    for y in 0..total {
        for x in 0..total {
            if dark(&modules, width, quiet, x, y) {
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
pub fn with_utf8_console<F: FnOnce() -> R, R>(f: F) -> R {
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
pub fn with_utf8_console<F: FnOnce() -> R, R>(f: F) -> R {
    f()
}
