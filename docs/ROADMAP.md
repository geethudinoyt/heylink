# Roadmap

## Done (v1 MVP)

- HLP/1: framed TCP, P-256 ECDH, HKDF, HMAC pairing/auth proofs, AES-256-GCM.
- 6-digit PIN comparison on both devices.
- Trust store with pinned public keys.
- Bidirectional file transfer with SHA-256 verification, resume and path sanitising.
- Bidirectional text clipboard sync with echo suppression.
- UDP broadcast discovery plus manual `ip:port`.
- Windows CLI + daemon; Task Scheduler autostart; firewall helper.
- QR pairing with a one-time token and pinned PC fingerprint; Android
  discovery-driven auto-reconnect; Wi-Fi join helper and a shared discovery
  port so tools keep working while the daemon runs.
- Android foreground service, share-sheet target, boot receiver, PIN dialog,
  Wi-Fi Direct and local-only hotspot helpers, in-app clipboard sync.

## Next

### Pairing and discovery
- mDNS/DNS-SD (`_heylink._tcp`) in addition to UDP broadcast, for networks that
  block broadcast.
- Pairing from the phone against a daemon with a small tray/notification UI.
- Show fingerprints in the UI so users can compare them out of band.

### Transfers
- Transfer queue with pause/cancel and per-file progress in the UI.
- Directory manifest (send a tree as one accepted job, not file by file).
- Clipboard images and file-URI clipboard support.
- On-demand clipboard sync on Android (Quick Settings tile or a small focused
  activity), since background clipboard access is blocked by the OS.
- Drag and drop on Windows.
- Bandwidth limits and compression for text.

### Robustness and security
- Ephemeral ECDH for forward secrecy (protocol v2).
- Android Keystore for the identity key.
- Rate limiting and automatic closing of the pairing window.
- Peer key rotation flow (forget + re-pair).
- Structured logging and a `heylink doctor` command.

### Transports
- Wi-Fi Direct assisted join from Windows: the Android app shows the group
  credentials and Windows joins it as a normal Wi-Fi network (`heylink wifi
  join`). A native Wi-Fi Direct/WPS handshake would remove the typing.
- USB: automatic `adb forward` detection when the phone is plugged in.
- Bluetooth RFCOMM for pairing/bootstrap only (slow for files).
- IPv6 and link-local addresses.

### Interoperability
- **Nearby Share / Quick Share**: not implementable. It is Google's Nearby
  Connections stack (BLE + Wi-Fi Direct/Bluetooth) tied to Google Play services;
  Google does not provide a Windows endpoint to third parties. What HeyLink does
  instead: the Android app is a share-sheet target, so any app can send to it.
- **ShareIt**: proprietary protocol, no public spec. HeyLink replaces it rather
  than talking to it.
- **LocalSend**: open HTTP/HTTPS protocol. A LocalSend-compatible endpoint on
  the Windows daemon would let the LocalSend Android app exchange files with
  the PC. Clipboard would still need HeyLink on both ends.
- **KDE Connect**: open protocol with an Android app. Implementing its
  file/clipboard plugins on Windows is possible but duplicates what HLP does.
- **SFTP/WebDAV server mode** on Windows so any Android file manager can connect.

### Platform
- macOS/Linux builds of the agent (the Rust code is mostly portable; autostart
  and firewall are Windows-specific today).
- Multiple simultaneous peers and a device list with live status.
- Localization, dark mode and Material You on Android.
