# HeyLink Protocol v1 (HLP/1)

HeyLink is a local-first bridge between a Windows PC and an Android phone.
It needs no account, no cloud and no internet: both devices find each other on
the same network (Wi-Fi LAN, Android hotspot, Wi-Fi Direct group, USB tethering
or an adb-forwarded socket) and talk directly over TCP.

Implementation language does not matter; this document is the contract.
There are two independent roles on every connection:

- **Initiator** - the device that opens the TCP connection (client).
- **Responder** - the device that accepts it (server).

Either platform can play either role. Roles are per connection, not per device.

## Ports

| Purpose | Default | Notes |
|---|---|---|
| TCP control / transfer | `47820` | The listener may use another port; it is advertised over discovery. |
| UDP discovery | `47821` | Broadcast announcements. |

## Device identity

Each installation owns one persistent P-256 key pair.

- `public` - SEC1 **uncompressed** point (65 bytes, starts with `0x04`), base64.
- `device id` - first 8 bytes of `SHA-256(public key bytes)`, lowercase hex
  (16 characters). The id is a stable nickname; the fingerprint is what trust
  checks use.
- `fingerprint` - full `SHA-256(public key bytes)`, lowercase hex.

The private key never leaves the device. The public key is sent in every
handshake.

## Discovery

A device that is listening broadcasts this JSON datagram to
`255.255.255.255:47821` every 3 seconds (UTF-8, one datagram, under 1200 bytes):

```json
{"t":"heylink-announce","v":1,"id":"0123456789abcdef","name":"DESKTOP-1",
 "platform":"windows","port":47820,"pairing":false,"ts":1730000000}
```

- `pairing` - true while the device is willing to pair a new peer.
- Receivers ignore their own `id` and drop entries older than 10 seconds.
- Optional probe: a device that just joined may broadcast
  `{"t":"heylink-probe","v":1}`; listeners answer with a unicast announce.
- Manual address entry (`ip:port`) is always supported and bypasses discovery.

## Framing

All integers are big-endian.

**Plaintext frame** (used during the handshake):

```
u8   type       1 = JSON, 2 = binary
u32  length     payload length (max 1 MiB)
u8[] payload
```

JSON payloads are UTF-8 objects. Binary payloads have their own layout,
described under "File transfer".

**Encrypted record** (used after the handshake completes):

```
u32  sealed_length     ciphertext length including the 16-byte GCM tag
u8[] ciphertext        AES-256-GCM(inner frame bytes)
```

- The inner plaintext is a complete frame (`type`, `length`, `payload`).
- Nonce: 12 bytes = `00 00 00 00` followed by the 8-byte big-endian counter.
- Every direction has its own key and its own counter starting at 0.
- Records are max `1 MiB + 64` bytes.

## Handshake

Both sides send one `hello`, then derive keys. All messages are plaintext JSON
frames.

Initiator -> Responder:

```json
{"t":"hello","v":1,"id":"0123456789abcdef","name":"My PC",
 "platform":"windows","caps":["file","clipboard","pair"],
 "pub":"<base64 uncompressed P-256 point>","nonce":"<base64 32 random bytes>",
 "listenPort":47820}
```

Responder -> Initiator (same shape) plus:

```json
{"paired":true,"pairingOpen":false}
```

- `paired` - the responder already trusts the initiator's public key.
- `pairingOpen` - the responder accepts a pairing request right now.
- `listenPort` - the sender's TCP listening port (0 if it has none). Peers
  store `ip:listenPort` instead of the ephemeral source port of the socket.

### Key derivation

```
shared       = ECDH-P256(own private key, peer public key)   // 32-byte X coordinate
salt         = initiator_nonce || responder_nonce            // 64 bytes
pair_key     = HKDF-SHA256(ikm=shared, salt, info="heylink/1/pair",    len=32)
session_key  = HKDF-SHA256(ikm=shared, salt, info="heylink/1/session", len=64)
key_i2r      = session_key[0..32]
key_r2i      = session_key[32..64]
pin          = zero_padded_decimal(u32be(HMAC-SHA256(pair_key,"heylink/1/pin")[0..4]) mod 1000000)
```

Both devices display the same 6-digit `pin`. A human must confirm on **both**
sides that the two screens show the same number before pairing is accepted.
This is what stops a man-in-the-middle.

### Pairing (peer not yet trusted)

The responder must have pairing open, otherwise it answers
`{"t":"error","code":"not-paired"}` and closes.

```
Initiator -> {"t":"pair","proof":"<base64 HMAC-SHA256(pair_key, 'heylink/1/pair-request')>"}
Responder -> {"t":"pair-ok","proof":"<base64 HMAC-SHA256(pair_key, 'heylink/1/pair-ack')>"}
```

Each side verifies the proof in constant time, stores the peer (id, name,
platform, public key, fingerprint), and proceeds to authentication.

### QR pairing (optional shortcut)

Instead of comparing a PIN, a device can show a QR code:

```
heylink://pair?v=1&addr=192.168.1.10:47820&fp=<responder fingerprint>&token=<one-time hex>
```

- `fp` pins the responder's public key (checked after `hello`).
- `token` is a one-time secret generated for this pairing window.
- The scanning device connects and adds to its `pair` message:

```json
"qr": "<base64 HMAC-SHA256(pair_key, 'heylink/1/qr' || token)>"
```

A responder that generated the token verifies this proof and may skip the PIN
comparison: scanning the code is the human consent. The token is accepted once
and the pairing listener exits. Without a valid token the normal PIN flow is
required.

### Authentication (both flows)

```
Initiator -> {"t":"auth","proof":"<base64 HMAC-SHA256(session_key, 'heylink/1/auth-initiator')>"}
Responder -> {"t":"auth-ok","proof":"<base64 HMAC-SHA256(session_key, 'heylink/1/auth-responder')>"}
```

After sending/receiving `auth-ok` both sides switch to encrypted records:

- Initiator reads with `key_r2i`, writes with `key_i2r`.
- Responder reads with `key_i2r`, writes with `key_r2i`.

If the peer id is known but its public key differs from the stored one, the
connection is refused with `{"t":"error","code":"identity-changed"}` until the
user forgets the old peer.

## Encrypted messages

JSON messages exchanged after authentication:

| `t` | Fields | Meaning |
|---|---|---|
| `ping` | `ts` | Keepalive, every 30 s. |
| `pong` | `ts` | Keepalive reply. |
| `clip` | `text`, `ts`, `origin`, `hash` | Clipboard text. `hash` = hex SHA-256 of `text`. `origin` = sender device id. Limit 256 KiB. |
| `text` | `text` | Send a text snippet without touching the clipboard. |
| `file-offer` | `xfer`, `name`, `size`, `sha256`, `mime` | Ask the peer to receive a file. |
| `file-accept` | `xfer`, `offset` | Receiver is ready; start at `offset` (resume). |
| `file-reject` | `xfer`, `reason` | Receiver declined. |
| `file-done` | `xfer`, `sha256` | All file bytes were written. |
| `file-complete` | `xfer`, `path` | Receiver verified the file. |
| `file-error` | `xfer`, `message` | Receiver failed. |
| `file-ack` | `xfer`, `received` | Optional progress ack every 4 MiB. |
| `bye` | `reason` | Graceful close. |
| `error` | `code`, `message` | Fatal protocol error. |

Unknown message types must be ignored (forward compatibility).

## File transfer

1. Sender computes `sha256` of the file and sends `file-offer` with a unique
   `xfer` id (16 random bytes, hex).
2. Receiver chooses a destination, checks for a resumable partial, and answers
   `file-accept` with `offset` (0 when starting fresh).
3. Sender seeks to `offset` and sends binary frames:

```
u8    header_len
u8[]  header JSON: {"t":"file-data","xfer":"...","offset":123}
u8[]  file bytes (chunk data max 256 KiB)
```

`offset` is the absolute file offset of the first byte in this frame.
4. After the last byte: `file-done`.
5. Receiver flushes, checks size and SHA-256, renames the partial file into
   place and sends `file-complete` (or `file-error`).

Partial files are kept as `<sha256>.part` inside the receiver's parts folder,
so an interrupted transfer can resume in a later session. A file whose hash
does not match is discarded.

Received paths are sanitized: no absolute paths, no `..`, no drive letters;
directories are created below the receive folder only.

## Clipboard

`clip` is sent when the local clipboard changes, and on connect if
`clipboard_on_connect` is enabled. Empty clipboard values are never synced.
The receiver writes it to its clipboard and remembers the `hash`, so the change
it caused is not sent back. Implementations should keep a small set of recently
seen hashes with timestamps and ignore duplicates for a few seconds.

Platform limits (important):

- Windows: clipboard access needs an interactive user session. The agent runs
  at user logon, not as a Windows service.
- Android 10+: background clipboard reads/writes are restricted by the OS
  (recent versions can deny even accessibility services). In-app clipboard
  works while the UI is visible; HeyLink's Android app does that and reports
  the limit.

## Errors and closing

`error` codes: `bad-version`, `bad-frame`, `not-paired`, `identity-changed`,
`pair-declined`, `pair-timeout`, `auth-failed`, `too-large`, `unsupported`.

Either side may close after sending an error. A close without `bye` is treated
as a network failure and the session is torn down.

## Persistence

Windows (`%APPDATA%\HeyLink\` unless `HEYLINK_HOME` is set):

```
identity.json   device id, name, private key (hex), public key, created_at
config.json     device name, port, clipboard flags, receive folder
peers.json      trusted peers with public keys and fingerprints
```

Android: app-private storage (`SharedPreferences` + files dir).

Restart survival comes from: persistent identity, persistent trust store, an
autostart entry (Windows Task Scheduler at logon / Android boot receiver), and
a foreground service on Android.

## Security notes

- All traffic after the handshake is encrypted and authenticated
  (AES-256-GCM) with keys derived from ECDH + HMAC proofs.
- v1 uses static identity keys, so it has no forward secrecy. A future version
  should add ephemeral ECDH keys per session.
- The 6-digit PIN is only meaningful when compared on both screens. Pairing
  windows are time-limited and should be rate-limited.
- No metadata is hidden: peers on the same network can see that HeyLink is
  running, the device name and its public key fingerprint.
