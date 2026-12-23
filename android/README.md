# HeyLink for Android

The Android half of HeyLink: local-first file transfer and clipboard sync with
a Windows PC over the LAN. It speaks **HLP/1**, the protocol in
[`../docs/PROTOCOL.md`](../docs/PROTOCOL.md), so it interoperates with the Rust
agent in `../agent`.

No account, no cloud, no internet: devices find each other over UDP broadcast
(or a manual IP), then talk directly over TCP.

## Requirements

- Android Studio (Ladybug or newer recommended) with Android SDK **35**.
- **JDK 17** or the JDK bundled with Android Studio (Gradle 8.9 supports up
  to Java 22; the Java 25 on this machine is not supported).
- Gradle **8.9** through the committed wrapper (`gradlew`, `gradlew.bat`,
  `gradle-wrapper.jar`, `gradle-wrapper.properties`).
- A device or emulator on Android 8.0 (API 26) or newer.

## Building

Built successfully with AGP 8.7.3, Kotlin 2.0.21, Gradle 8.9, JDK 17 and
compile/target SDK 35. The output is
`app/build/outputs/apk/debug/app-debug.apk`.

With Android Studio:

1. `File > Open` and select this `android/` folder.
2. Sync and run `app` on a device or emulator.

From a terminal (JDK 17 is required; Gradle 8.9 does not support Java 25):

```powershell
$env:JAVA_HOME    = "D:\games\heymamas\.toolchain\jdk17"
$env:ANDROID_HOME = "D:\games\heymamas\.toolchain\android-sdk"
cd D:\games\heymamas\android
.\gradlew.bat assembleDebug
.\gradlew.bat assembleRelease   # signed APK: app/build/outputs/apk/release/app-release.apk
.\gradlew.bat installDebug   # device or emulator connected through adb
```

## Permissions

| Permission | Why |
|---|---|
| `INTERNET`, `ACCESS_NETWORK_STATE` | TCP sessions and UDP discovery |
| `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE`, `CHANGE_WIFI_MULTICAST_STATE` | Wi-Fi Direct/hotspot, discovery broadcasts, multicast lock |
| `NEARBY_WIFI_DEVICES` (13+) / `ACCESS_FINE_LOCATION` (≤ 12) | Wi-Fi Direct and local-only hotspot |
| `POST_NOTIFICATIONS` (13+) | Foreground service, transfers, pairing |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE` | Persistent `LinkService` |
| `RECEIVE_BOOT_COMPLETED` | Optional autostart after reboot |
| `WAKE_LOCK` | Partial wake lock and Wi-Fi lock while the service runs |

## Features

- **Foreground `LinkService`** (`START_STICKY`) with the TCP listener (47820,
  ephemeral fallback when busy), UDP discovery on 47821 every 3 s, peer expiry
  after 10 s, partial wake lock + Wi-Fi/multicast locks for screen-off work.
  Start/stop from the UI; optional autostart via `BootReceiver`.
- **HLP/1**: 5-byte frame header, 1 MiB payload cap, AES-256-GCM records with
  per-direction keys and big-endian counters, initiator and responder roles,
  ECDH P-256 + HKDF-SHA256, PIN pairing with human confirmation on both sides,
  HMAC authentication proofs, persistent identity and trust store.
- **File receive**: trusted peers only, sanitized names, resumable
  `<sha256>.part` files, SHA-256 verification, final move to
  `Android/data/dev.heylink.app/files/Download/HeyLink`, progress notifications.
- **File send**: share sheet (`ACTION_SEND` / `ACTION_SEND_MULTIPLE`, text and
  content URIs), SAF picker, two-pass SHA-256 then streaming, 256 KiB chunks,
  resume from the receiver's offset.
- **Clipboard sync**: in-app while the activity is visible, with hash-based
  echo suppression. Toggle in Settings. Background clipboard access is
  restricted by Android itself.
- **Pairing UI**: nearby devices (name, platform, address, pairing flag),
  trusted devices with Send/Forget, PIN dialog, manual "Connect by IP", and
  QR pairing (`heylink://pair?...` deep link or the built-in scanner) with
  one-time-token proof and pinned PC fingerprint.
- **Wi-Fi helpers**: create a Wi-Fi Direct group (shows network name,
  passphrase and group-owner address) and a local-only hotspot (shows SSID and
  password).
- **Settings**: device name, TCP port, autostart, clipboard sync, allow
  pairing, receive folder path.
- **Notifications**: connection state, transfer progress/completion, pairing
  requests (high priority when the activity is not visible), received text.

## Source layout

```
app/src/main/java/dev/heylink/app/
  HeyLinkApp.kt / AppContainer.kt      process-wide singletons
  MainActivity.kt / SettingsActivity.kt
  clipboard/ClipboardSync.kt
  crypto/  HlpCrypto.kt Identity.kt RecordCipher.kt
  data/    Settings.kt TrustStore.kt PeerRecord.kt DiscoveredPeer.kt
  net/     HlpFraming.kt HlpChannel.kt Discovery.kt PeerSession.kt
           SessionManager.kt SessionModels.kt PairPayload.kt
  service/ LinkService.kt BootReceiver.kt NotificationHelper.kt
  transfer/ FileSource.kt TransferPaths.kt FileNames.kt FileReceiver.kt FileSender.kt
  ui/      SessionAdapter.kt DiscoveredPeerAdapter.kt TrustedPeerAdapter.kt
  util/    Hex.kt AppVisibility.kt
  wifi/    WifiDirectHelper.kt HotspotHelper.kt
```

## Known limitations

- **Verified on an Android 15 (API 35) emulator**: build and launch, foreground
  service and listener, PIN pairing with the Rust agent (matching 6-digit code),
  QR pairing through the `heylink://pair` deep link (same payload the scanner
  produces) with no PIN dialog, file transfer Windows→Android and
  Android→Windows, in-app clipboard sync in both directions, reconnect after a
  daemon restart, and service autostart after a device reboot. **Not tested on
  physical hardware**: camera scanning, Wi-Fi Direct, hotspot, OEM battery
  management and screen-off behavior.
- **Clipboard on Android 10+.** Background clipboard access is restricted by
  the OS (the API 35 emulator denied it even to accessibility services), so
  clipboard sync works while the HeyLink screen is visible. File and text
  snippet transfer keep working in the background. `clipboard_on_connect` is
  not implemented.
- **Identity keys are not in the Android Keystore yet.** They are stored in
  app-private `SharedPreferences` (`allowBackup=false`). Moving them to the
  Keystore is a documented TODO in `Identity.kt`.
- **Wi-Fi Direct/hotspot depend on the OEM.** Some devices disable Wi-Fi Direct
  while a hotspot is active, require location services to be on, or do not
  support local-only hotspots. The helpers report failures instead of crashing.
  The hotspot reservation is released when the activity is destroyed.
- **Share URIs are queued only in memory.** If nothing is connected, shared
  text/URIs wait for the next connection in the same process; content URI
  grants can expire if the activity task goes away.
- **Reconnect.** Established outbound sessions retry with backoff; on service
  start the app tries each trusted peer's last known address, and discovery
  reconnects to trusted devices automatically (15 s cooldown). Manual connects
  try three times. A PC that never announces and was never connected from the
  phone needs its address entered once.
- **Pairing edge case.** If one side forgets a peer while the other still
  trusts it, pairing from the forgetting side is refused. Forget the peer on
  both devices, then pair again.
- **Discovery is IPv4 broadcast only.** Manual IP entry covers networks where
  broadcast is filtered.
- **No forward secrecy** (static identity keys, as specified for HLP/1 v1).

## Security notes

- All post-handshake traffic is encrypted and authenticated with AES-256-GCM.
- Pairing requires the same 6-digit PIN on both screens, confirmed by a human
  on each side; the window times out after 60 seconds and only one request is
  shown at a time.
- Received file names are sanitized (no directories, `..`, drive letters,
  control characters or Windows reserved names) and all files land below the
  app's own external files directory.
- No private keys or clipboard plaintext are ever logged.
