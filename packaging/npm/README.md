# heylink

Local-first clipboard and file bridge between a Windows PC and an Android phone.
No account, no cloud, no internet: the two devices talk directly over your local
network, encrypted.

## What it does

- **Clipboard sync both ways** - copy on the laptop, paste on the phone, and the
  other way around (text).
- **File transfer both ways** - single files or whole folders.
- **One-time pairing** - scan a QR code, or compare a 6-digit PIN.
- **Encrypted sessions** - P-256 ECDH, HKDF-SHA256, AES-256-GCM, pinned keys.
- **Stays connected** - reconnects after sleep, network changes, restarts and
  reboots (optional autostart).
- **Any local link** - same Wi-Fi, phone hotspot, Windows hotspot, Wi-Fi Direct,
  USB tethering or adb.

## Requirements

- Windows 10 or 11.
- The HeyLink Android app for your phone:
  https://github.com/geethudinoyt/heylink/releases

## Install

```powershell
npm install -g heylink
```

## Quick start

```powershell
heylink setup
heylink firewall        # once, from an admin terminal
heylink pair --qr       # scan the code with the HeyLink Android app
heylink serve           # keep it running (or: heylink autostart install)
```

Send a file:

```powershell
heylink send .\photo.jpg --to "MyPhone"
```

No shared Wi-Fi? In the phone app press **Hotspot** or **Wi-Fi Direct**, then:

```powershell
heylink wifi join --ssid "<name>" --password "<password>"
```

## Commands

```
heylink setup                     identity + config + next steps
heylink serve                     run the daemon
heylink pair --qr                 one-time QR pairing
heylink pair --addr IP[:PORT]      pair by address (PIN confirmation)
heylink send PATH... --to NAME    send files or folders
heylink text --to NAME "hello"    send a text snippet
heylink devices                   trusted + nearby devices
heylink peers list                trusted devices
heylink clipboard status|on|off
heylink config list|get|set
heylink autostart install
heylink wifi join --ssid NAME --password PASS
heylink status
```

## Privacy

Everything is peer to peer on your own network. There are no accounts, no
telemetry and no servers. Files and clipboard text only go to devices you
explicitly paired with.

## Links

- Source, docs and the Android app:
  https://github.com/geethudinoyt/heylink
- Protocol specification:
  https://github.com/geethudinoyt/heylink/blob/main/docs/PROTOCOL.md
- Issues: https://github.com/geethudinoyt/heylink/issues
