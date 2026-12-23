# HeyLink

A local-first bridge between a Windows laptop and an Android phone:

- send files both ways (phone → PC and PC → phone),
- sync the text clipboard both ways,
- mirror phone notifications into the desktop app,
- no account, no cloud, no internet connection,
- pair once, then it reconnects over the local network and survives reboots.

Everything runs over a direct encrypted TCP connection between the two devices.

```
heylink.exe send .\report.pdf --to MyPhone
heylink.exe serve
```

## Status

The Windows agent is implemented and tested on Windows 11 (Rust 1.100).
The Android app builds (`assembleDebug`, lint has no errors) and was tested on
an Android 15 (API 35) emulator against the Rust agent: PIN pairing, file
transfer in both directions, in-app clipboard sync in both directions,
reconnect after a daemon restart, and autostart after a device reboot.
Background clipboard access while another app is in front is limited by
Android itself (see below). The wire protocol is shared and documented in
[docs/PROTOCOL.md](docs/PROTOCOL.md).

| Feature | Windows agent | Android app |
|---|---|---|
| Discovery + manual IP | yes | yes |
| Pairing with PIN comparison | yes | yes |
| Encrypted session (AES-256-GCM) | yes | yes |
| File send / receive | yes | yes |
| Clipboard text sync | yes | yes (in-app; Android limits background access) |
| Autostart after reboot | Task Scheduler | Boot receiver + foreground service |
| Wi-Fi Direct / hotspot helpers | join as normal Wi-Fi | yes |

See [docs/ROADMAP.md](docs/ROADMAP.md) for what comes next.

## Repository

```
agent/     Rust CLI + daemon for Windows
android/   Kotlin Android app
docs/      protocol, architecture, roadmap
```

## Install from a terminal

Windows agent and desktop app, pick one:

```powershell
npm install -g heylink                                       # CLI from the public npm registry
npm install -g D:\games\heymamas\packaging\npm                 # npm shim (from this repo)
powershell -ExecutionPolicy Bypass -File .\scripts\install.ps1  # GUI + CLI in %LOCALAPPDATA%\HeyLink
cargo install --path .\agent                                   # Rust install into the cargo bin dir
.\dist\heylink.exe --help                                      # or run the portable exe
.\dist\heylink-gui.exe                                         # the desktop app (no terminal)
```

Android:

```powershell
adb install -r .\dist\HeyLink-release.apk
```

Or install straight from the internet (GitHub release):

```powershell
irm https://raw.githubusercontent.com/geethudinoyt/heylink/main/scripts/install.ps1 | iex
```

Public downloads: https://github.com/geethudinoyt/heylink/releases
(`heylink.exe`, `heylink-gui.exe`, `HeyLink-release.apk`, `HeyLink-release.aab`).

`dist\` holds the ready-made products: the CLI, the desktop app, the signed
APK (sideload) and the AAB (Play Store upload).

- npm: `heylink` is published -> `npm install -g heylink`
- GitHub release: https://github.com/geethudinoyt/heylink/releases
- Play Store: upload `dist\HeyLink-release.aab` from a developer account.

About the other install styles people use on Linux/macOS: `curl ... | bash`,
`brew` and `paru` are package-manager or installer-script specific to the app
being installed. HeyLink is a native Windows app, so its equivalents are the
PowerShell one-liner above, `npm install -g heylink`, or the portable exe.
`bun install -g heylink` also works because the npm package is a normal npm
package. There is no Homebrew tap or AUR package.

To publish a new npm version, bump the version in
`packaging/npm/package.json`, then:

```powershell
cd packaging\npm
npm publish --access public
```

## Quick start (Windows)

Build:

```powershell
cd agent
cargo build --release
```

The binary is `agent\target\release\heylink.exe`.

Set up this PC and pair with the phone:

```powershell
heylink init
heylink pair --qr                       # scan the QR with the phone app
```

Both screens show the same 6-digit code. Confirm on both.

Run the daemon (receives files, syncs clipboard):

```powershell
heylink serve
```

Keep it after reboot and allow the ports through the firewall (admin terminal):

```powershell
heylink firewall
heylink autostart install
```

Files land in `Downloads\HeyLink` by default.

## Quick start (Android)

1. Install Android Studio, SDK 35 and JDK 17.
2. Open `android/`, let Gradle sync, run `app` on the phone.
3. Start the service in the app and enable clipboard sync.
4. Pair from the PC with `heylink pair --qr` and scan the code, or enter the
   PC address in the app.

`android/README.md` has the details.

### Build the APK from a terminal

The project has a committed Gradle wrapper. JDK 17 is required (Gradle 8.9
does not support Java 25). On this machine the toolchain was installed under
`.toolchain/` (gitignored):

```powershell
$env:JAVA_HOME    = "D:\games\heymamas\.toolchain\jdk17"
$env:ANDROID_HOME = "D:\games\heymamas\.toolchain\android-sdk"
cd D:\games\heymamas\android
.\gradlew.bat assembleDebug
# APK: app\build\outputs\apk\debug\app-debug.apk
```

Install it on a connected device or running emulator:

```powershell
& "$env:ANDROID_HOME\platform-tools\adb.exe" install -r .\app\build\outputs\apk\debug\app-debug.apk
```

### Installing on your phone (Play Protect)

The ready-to-use APK is `dist\HeyLink-release.apk`, release-signed with a local
HeyLink key. It is not distributed through the Play Store, and Play Protect
warns about apps installed from outside it. Installing over adb usually skips
the warning:

```powershell
& "$env:ANDROID_HOME\platform-tools\adb.exe" install -r D:\games\heymamas\dist\HeyLink-release.apk
```

If the phone still blocks it, tap "More details -> Install anyway", or
temporarily turn off scanning (Play Store -> profile -> Play Protect ->
settings -> "Scan apps with Play Protect"). HeyLink requests no SMS, call,
payment or accessibility permissions.

The script `scripts/phone-install.ps1` does the adb part for a connected phone:
it disables the install verifier and installs the APK.

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\phone-install.ps1
```

After a sideloaded install, Android may also hide special access behind
"Restricted settings": Settings -> Apps -> HeyLink -> menu -> "Allow restricted
settings", before notification access can be enabled.

To rebuild the signed release APK:

```powershell
cd D:\games\heymamas\android
.\gradlew.bat assembleRelease
# APK: app\build\outputs\apk\release\app-release.apk
```

Signing uses `keystore.properties` and `keystore/heylink-release.jks` (both
gitignored; keep the keystore if you want to update the app later).

## Commands

```
heylink setup                    identity + config + the next steps to run
heylink init                     create identity + default config
heylink serve [--port N]          run the daemon (Ctrl+C stops it)
heylink pair --addr IP[:PORT]     pair (or --device NAME from discovery)
heylink pair --device NAME
heylink pair --qr                one-time QR pairing (scan with the app)
heylink pair --qr --ascii        same, for terminals without Unicode blocks
heylink pair --qr --ip 10.0.0.5  override the address put in the QR code
heylink pair --listen            wait for the phone to connect and pair
heylink send PATH... --to NAME|ID|IP[:PORT]
heylink text --to NAME "hello"    send a text snippet
heylink devices                  trusted + currently discovered devices
heylink peers list               trusted devices
heylink peers forget NAME|ID     drop trust in a device
heylink clipboard status|on|off
heylink config list|get|set KEY VALUE
heylink autostart install|uninstall|status
heylink wifi join --ssid NAME --password PASS
                                 join the phone hotspot / Wi-Fi Direct network
heylink status
heylink update [--check]         update from the GitHub release
heylink firewall                 add TCP 47820 and UDP 47821 rules (admin)
```

Settings: `device_name`, `port`, `clipboard_sync`, `clipboard_on_connect`,
`auto_accept`, `discovery`, `download_dir`.

Data lives in `%APPDATA%\HeyLink` (override with `HEYLINK_HOME`), received files
in `Downloads\HeyLink` (override with `HEYLINK_DOWNLOAD_DIR` or `download_dir`).

## How it compares to Phone Link

| | HeyLink | Microsoft Phone Link |
|---|---|---|
| Account / cloud | none, device to device | Microsoft account and cloud services |
| Clipboard both ways | yes (text) | yes, with limits |
| File transfer both ways | yes | phone ↔ PC through the app |
| Works with no internet | yes (LAN, hotspot, Wi-Fi Direct, USB) | varies by feature |
| Pairing | QR or 6-digit PIN, local | account sign-in + Bluetooth |
| Protocol | open HLP/1 (documented) | proprietary |
| SMS / calls / notifications | not yet (see roadmap) | yes |

HeyLink does less than Phone Link today, but what it does is fully local,
encrypted and works in both directions without an account.

## Connection methods

Both devices must be able to reach each other over IP. Any of these work:

| Situation | What to do |
|---|---|
| Same Wi-Fi / LAN | Just run both apps. Discovery finds the peer, or enter the PC IP. |
| Phone hotspot | Enable the hotspot on the phone, connect the PC to it, then use the phone's hotspot IP (usually `192.168.43.1`). |
| Windows mobile hotspot | Enable it on the PC, connect the phone, enter the PC address shown by `heylink devices`/`status`. |
| Wi-Fi Direct | In the app, create a group and note the SSID/password/owner IP (`192.168.49.1`). Join that network from Windows, then connect to that IP. |
| USB tethering | Turn it on, Windows gets a new adapter, use the phone's address. |
| USB, no network at all | `adb forward tcp:47830 tcp:47820` then `heylink pair --addr 127.0.0.1:47830`. Reverse direction: `adb reverse tcp:47820 tcp:47820`. |

Bluetooth is not a transport yet (slow and platform-specific); it is on the
roadmap for pairing only.

AP isolation ("client isolation") on public Wi-Fi blocks device-to-device
traffic. Use a hotspot or Wi-Fi Direct in that case.

## Nearby Share / ShareIt

HeyLink does not speak Nearby Share or ShareIt:

- Nearby Share / Quick Share is Google's proprietary Nearby Connections stack
  and requires Google Play services. There is no third-party Windows endpoint.
- ShareIt is closed source with no public protocol.

What you get instead: the Android app registers as a share target, so any app's
share sheet can send to it, and both sides speak the open HLP/1 protocol.
Interop with LocalSend or KDE Connect could be added later (see the roadmap).

## Persistence

- Windows: `heylink autostart install` registers a Task Scheduler task that runs
  `heylink serve` at logon. It runs in your user session, which the clipboard
  requires; it is not a Windows service.
- Android: the foreground service with `START_STICKY`, plus a boot receiver
  when "autostart" is enabled in the app.
- Identity and trust are stored on disk, so peers stay paired across restarts.
  Reboots, network changes and sleep are handled by reconnecting.

Battery optimization on some phones can kill the service; exempt the app if
you want it to stay connected.

## Security

- Pairing uses P-256 ECDH, HKDF-SHA256 and a 6-digit code that a human must
  compare on both screens.
- Every session after pairing is encrypted and authenticated with
  AES-256-GCM; the peer's key is pinned.
- Received file names are sanitised and kept inside the receive folder.
- Traffic never leaves the local network. No telemetry, no accounts.

Limitations: v1 has no forward secrecy (static keys), and a paired device is
fully trusted for clipboard and file sending until you forget it.

## Troubleshooting

| Symptom | Fix |
|---|---|
| Phone not discovered | Check both are on the same network, run `heylink firewall` as admin, disable AP isolation, or use `--addr`. |
| `pair` says "not accepting pairing" | Start the service in the Android app; it must be running and listening. |
| Pairing code differs | Someone/something is in the middle, or you connected to another device. Cancel and retry. |
| Clipboard not syncing from Android | Android 10+ blocks background clipboard access. Keep the HeyLink screen open while copying; file and text-snippet transfers keep working in the background. |
| Clipboard not syncing from Windows | `heylink serve` must run in your logged-in session (`clipboard_sync` on). |
| Port already in use | Another instance is running. Stop it or `heylink serve --port 47830`. |
| Connection drops when the screen turns off | Disable battery optimization for the app; keep the foreground notification. |
| Send fails with a timeout | Check the address (`heylink devices`), firewall, and that the daemon is running on the receiver. |
| Emulator cannot reach the PC | Use `adb reverse tcp:47841 tcp:47820` and connect the app to `127.0.0.1:47841`, or `adb forward tcp:47840 tcp:47820` and connect the PC to `127.0.0.1:47840`. |
| Pairing fails after forgetting a device | Forget the peer on both devices, then pair again. |
| Android does not reconnect after reboot | Enable autostart in the app, disable battery optimization, and keep both devices on the same network. |

## Docs

- [Protocol (HLP/1)](docs/PROTOCOL.md)
- [Architecture](docs/ARCHITECTURE.md)
- [Roadmap](docs/ROADMAP.md)
