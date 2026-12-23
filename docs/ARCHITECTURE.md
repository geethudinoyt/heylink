# Architecture

HeyLink is two apps that speak one small protocol:

```
┌──────────────────────────┐                    ┌──────────────────────────┐
│ Windows agent (Rust)     │      TCP 47820     │ Android app (Kotlin)     │
│                          │◄──────────────────►│                          │
│ heylink serve (daemon)   │  AES-256-GCM       │ LinkService (foreground) │
│ heylink pair / send ...  │  after ECDH+PIN    │ UI + share sheet         │
│ clipboard watcher        │                    │ clipboard sync           │
│ UDP discovery 47821      │                    │ UDP discovery 47821      │
└──────────────────────────┘                    └──────────────────────────┘
                 ▲                                             ▲
                 └──────────── same Wi-Fi / hotspot ────────────┘
                        (or Wi-Fi Direct, USB tethering,
                         adb-forwarded socket, manual IP)
```

No server, account or cloud is involved. Every byte goes device to device.

## Repositories layout

```
agent/     Rust CLI + daemon for Windows (the reference implementation)
android/   Kotlin Android app (Gradle project)
docs/      protocol and design documents
```

## Pieces

### Windows agent (`agent/`)

| Module | Responsibility |
|---|---|
| `main.rs` | clap command line |
| `client.rs` | user commands: init, pair, send, text, devices, peers, clipboard, config, status |
| `daemon.rs` | `serve`: TCP accept loop, connection registry, clipboard broadcast |
| `handshake.rs` | HLP/1 hello, PIN, pairing and authentication |
| `crypto.rs` | P-256 identity and ECDH, HKDF, HMAC, PIN derivation |
| `wire.rs` | framed JSON/binary records and AES-GCM record layer |
| `transfer.rs` | file offer/accept/chunks/done, resume, checksum, path sanitising |
| `discovery.rs` | UDP broadcast presence directory |
| `clipboard.rs` | clipboard watcher and echo suppression |
| `config.rs` | identity, peers and settings on disk |
| `autostart.rs` | Task Scheduler entry and firewall rules |

The daemon runs in the user session (not as a Windows service) because the
clipboard is only reachable there. Persistence across reboots is done with a
Task Scheduler task at logon.

### Android app (`android/`)

The phone runs a foreground service that owns the socket, the discovery
announcer and the clipboard bridge. The activity is only a controller. A boot
receiver restarts the service when "autostart" is enabled. See
`android/README.md` for the class map.

## Session lifecycle

1. Both devices are on a reachable network (or a forwarded socket). One has a
   TCP listener; the other connects.
2. `hello` exchange: device names, platform, public keys, 32-byte nonces.
3. Both derive a pair key and a session key from ECDH + HKDF. A 6-digit PIN is
   shown; a human compares it on both screens.
4. If the peer is unknown: `pair` / `pair-ok` proofs, then both store the peer.
5. `auth` / `auth-ok` proofs.
6. Everything after that is AES-256-GCM encrypted with per-direction counters.
7. The connection carries clipboard messages, file transfers, pings and text
   until one side closes.

The full wire format is in [PROTOCOL.md](PROTOCOL.md).

## Transfer reliability

- Files are hashed with SHA-256 before sending.
- The receiver writes to `parts/<sha256>.part` and reports its current length
  as the resume offset.
- A complete file is verified, then moved into the receive folder.
- Name collisions get a ` (1)` suffix. Incoming names are sanitised against
  path traversal and Windows reserved names.

## Clipboard

- Windows: the daemon polls the clipboard every 500 ms in the user session.
- Android 10+: background clipboard access is restricted by the OS. While the
  activity is visible, in-app access works; HeyLink's Android app does not try
  to bypass the restriction.
- Echo suppression: text is identified by SHA-256; hashes recently applied
  from a peer are ignored by the local watcher for 10 seconds.

## Persistence

| What | Windows | Android |
|---|---|---|
| Identity key | `%APPDATA%\HeyLink\identity.json` | app-private prefs/files |
| Trusted peers | `%APPDATA%\HeyLink\peers.json` | app-private prefs |
| Settings | `%APPDATA%\HeyLink\config.json` | SharedPreferences |
| Received files | `Downloads\HeyLink` (configurable) | `Android/data/<pkg>/files/Download/HeyLink` |
| Restart | Task Scheduler at logon | BootReceiver + foreground service |

`HEYLINK_HOME` overrides the Windows data folder (useful for running two
instances on one machine).

## Threat model

In scope: passive sniffing on the LAN, active MITM during pairing, a malicious
device on the same network, path traversal in received file names, clipboard
injection from an untrusted device.

Out of scope in v1: a compromised endpoint, someone with the unlocked phone or
PC, traffic analysis/metadata hiding, forward secrecy (static keys), denial of
service.

Trust is pinned: once a peer is paired, its public key must not change; a
different key under the same id is rejected until the user forgets the peer.
