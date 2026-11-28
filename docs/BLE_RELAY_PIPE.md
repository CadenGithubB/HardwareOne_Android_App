# BLE relay pipe — Android side (phone link v2 over HW1-PIPE-v1)

**Phone link v2.** The outer channel (HW1-PIPE-v1), GATT UUIDs, advertising and MTU rules are
unchanged; the inner session is the firmware's phone link v2 (wire version byte still 1): three
stream slots (two relay, one app console), flag bytes and a capability word in HELLO / HELLO_ACK,
LINK_STATE both ways, error codes 16–19, the firmware 1.0 extension rules (sizes are minimums,
must-understand bits, UNSUPPORTED for unknown ops; see [Extension rules](#extension-rules)), the pairing code from `phone pair new`, and a relay switch separate from
starting the link. The firmware working source (`BLE_PhonePipeCore.h`,
`BLE_PhonePipeConsoleCore.h`, `BLE_PhonePairCode.h`) and its reference phone
(`tools/phone_link_peer/hw1peer`) are the specification; the app replays the firmware's v2
fixtures byte for byte (see [Tests](#tests)). There is no v1 inner path any more.

**Status: experimental; phone link v2 not yet tested on hardware.** The earlier stage-4 contract
(two relay streams, no console) was qualified on hardware on 2026-10-17, with the gaps listed under
[Qualification](#qualification--results-2026-10-17): a Pixel on GrapheneOS carried a HardwareOne
P4's relay traffic in both P4 client modes, through the phone's VPN, and recovered by itself from
the lifecycle events below. The outer channel, GATT surface and lifecycle handling are unchanged
since then; the v2 inner session, the relay switch, the pairing code and the console stream have
run only against the firmware's fixtures in unit tests. Timings quoted elsewhere on this page are
design targets unless the Qualification section gives a measurement.

The contract is the Android ↔ firmware decision record kept with the firmware project, with the
reasoning in its Android/firmware exchange notes. The IDs in
brackets (R13, FW-5, …) are its item IDs, which the code comments also cite. Where this page and the
firmware working source disagree, the firmware wins for interop and the difference is a bug to report.

## What it is

When a HardwareOne ESP32-P4 is away from usable Wi-Fi it can reach its existing HTTPS relay through
the phone:

```
P4 HTTP → P4 TLS → pipe frames → HW1-PIPE-v1 over BLE → this app (GATT server) → TCP socket → VPN → relay
```

- **TLS is end to end between the P4 and the relay.** The app forwards opaque bytes. It never
  decrypts TLS, parses or rewrites HTTP, injects tokens, substitutes certificates, installs a CA or
  acts as a proxy. The P4 keeps the same URL, CA, certificate identity and token on both paths.
- **The BLE hop has its own encryption.** Every pipe frame travels inside HW1-PIPE-v1, an app-layer
  channel keyed by the link secret both sides hold: a pairing code made by the device
  (`phone pair new`) or a passphrase of your own (`phone secret`). There is no Bluetooth pairing,
  no bond and no address authority: proving the secret is the only admission.
- The phone sees only the destination, byte counts and timing.
- **The phone is the BLE peripheral**; the P4 is always the central. No hotspot, no tethering, no
  port forwarding, no VPN on the P4.
- Path selection (Wi-Fi first, one pre-HTTP fallback) is the P4's job. The app serves streams; it
  never picks routes, reconnects a failed socket or replays bytes.
- The pipe is separate from the console link and its Secure Channel v1: it shares no code, key or
  bond with it. (It replaces the hotspot-based Home AI bridge, which terminated TLS on the phone and
  was removed in 2.7.1.) The same link can carry the **app console** as stream slot 2 (see
  [App console stream](#app-console-stream)): the app's console runs over it when the device
  offers it, as an alternative to the direct console connection.

Code: `app/src/main/java/com/hardwareone/console/pipe/`, screen `ui/PhonePipeScreen.kt`.

| Responsibility | Owner |
| --- | --- |
| Pure bounded protocol/stream state (no Android, no sockets, no clocks) | `PipeSession`, `PipeWire`, `PipeTarget` |
| HW1-PIPE-v1 initiator: handshake, DATA sealing, unsigned counters | `PipeSecureChannel` |
| Secret entry rules (pairing code or passphrase) and PSK derivation | `PipeSecret`, `PipePairCode` |
| Console records (codec, validation, reassembly) and the console endpoint | `PipeRecords`, `PipeConsole` |
| One session at a time, one notification outstanding, completion deadline, teardown, per-stream sockets, generations | `PipeEngine` |
| VPN-bound DNS + single TCP connect | `VpnPipeConnector` (`PipeNetwork.kt`) |
| GATT server instances, CCCD admission, advertising, instance retirement | `PipeGattServer` |
| ATT request decision table | `PipeAttPolicy` |
| Global 30 s authentication cooldown | `PipeCooldown` |
| Secret and destination storage | `PipeStore`, `PipeConfig` |
| Foreground service, boot/update receiver, runtime (PSK, VPN tracking, adapter receiver, wake lock) | `PhonePipeService`, `PipeBootReceiver`, `PipeRuntime` |
| Process-wide state, intents and status wording | `PhonePipe` |

Threads: Bluetooth callbacks only copy their value and queue an event. One engine thread processes
events in order, submits notifications and runs timers, and never holds the engine lock across the
notify binder call. A separate watchdog thread enforces the notification deadline. Broadcasts, VPN
changes and session ends hop onto one runtime thread. Each stream has its own connect, reader and
writer threads, which block only on their own socket.

## Prerequisites

**Phone**

- Android 8.0+ (API 26) with BLE peripheral support (`isMultipleAdvertisementSupported()`); the
  page says so if advertising is impossible. Qualification uses a Pixel on GrapheneOS 2026061800
  or later (earlier builds can hold every notification completion forever after a congested
  disconnect).
- The app built from this repository, installed as an ordinary APK. No Google services.
- Permissions: **Nearby devices** (`BLUETOOTH_CONNECT` + `BLUETOOTH_ADVERTISE`, Android 12+) is
  required. Notifications (Android 13+) are optional but make the service and the tap-to-resume
  fallback visible. On GrapheneOS the per-app **Network** toggle must be on.
- **WireGuard** (or any VPN app — Android does not let an app tell which) with a tunnel whose
  AllowedIPs route the relay address, and **this app not excluded** from it. If the P4's URL uses
  a DNS name, the tunnel needs a DNS server (`DNS =` in WireGuard) that its own AllowedIPs route;
  otherwise every DNS-name OPEN is refused with code 5 rather than resolved outside the tunnel. An
  IP-literal URL needs no DNS.
- *Always-on VPN* is recommended so the tunnel comes back by itself. *Block connections without
  VPN* (lockdown) is optional: the pipe fails closed on its own (VPN-bound DNS and sockets, route
  checks, stream teardown on loss).
- One-time recovery setup (see "Lifecycle and recovery"): battery **Unrestricted**, GrapheneOS
  Bluetooth timeout left **off** (the default).

**P4 firmware**: a build with `ENABLE_BLE_PHONE_PIPE` speaking phone link v2 (max_streams 3 in its
pipe HELLO). An older stage-4 build (max_streams 2) is refused (BAD_PROTOCOL, as the firmware's
reference phone does); update the firmware. The fixtures X1, X2 (v2), X3 and X4 are the firmware's.

## Setup

Nothing is learned from traffic. The phone serves exactly one relay destination and refuses an
OPEN for anything else before DNS or TCP.

1. **On the P4** (the commands are the firmware's; its `docs/COMMAND_REFERENCE.md` is
   authoritative). The Bluetooth boot role must be the client stack (`blemode client`, the
   default). Then either:
   - **Pairing code (relay and app console):** sign in as a super admin on serial or the OLED and
     run `phone pair new` (or Bluetooth › Phone › New code and pair on the OLED). The device makes a
     16-symbol code, shows it once (`XXXX-XXXX-XXXX-XXXX`, never logged) and keeps pairing open for
     3 minutes. The console is offered only with such a code and `bleconsole on`.
   - **Passphrase (relay only):** `phone secret <passphrase>` (super admin, serial or OLED, never
     over Bluetooth), then `openphone` and `phone pair` (a 60 s window) while the phone advertises.
2. **On the phone**: ⚙ Settings → **BLE relay pipe**.
   - Enter the code (dashes, spaces and case do not matter; I and L read as 1, O as 0) or the same
     passphrase. The field says which it is as you type ("Valid pairing code", or the passphrase
     rules below). It never leaves the phone.
   - For the relay, enter the P4's AI base URL exactly as configured there, for example
     `https://relay.example.com:8443/v1`, and tap **Approve destination**. The page shows what will
     be approved (`relay.example.com:8443`, DNS name). IP literals such as `https://192.0.2.10/v1`
     or `https://[2001:db8::10]:8443/v1` work too. Forms the firmware would read differently are
     refused with a reason: shorthand/octal/hex IPv4, IPv6 zone IDs, embedded dotted IPv4 or
     IPv4-mapped IPv6, trailing dots, empty or over-long labels, U-labels (use the `xn--` form),
     ports outside 1–65535.
     The destination is needed for the relay only: with a secret alone the link runs and the device
     is told the relay is off.
   - Tap **Start** and grant Nearby devices (and notifications) if asked. The status reads
     *Waiting for HardwareOne*.
3. **On the P4**: `phone status` (or `relay status`). The phone goes *Authenticating* → *Secure
   channel up* → *Ready (phone side)*, and *Ready* once the P4 sends its first OPEN.
   `bleautoreconnect phone on` makes the P4 reconnect by itself at boot and after a drop.

**Relay switch.** The page's **Relay** switch (on by default) is separate from Start/Stop: with it
off the link (and the console) stays up, the phone announces RELAY_ON 0 (LINK_STATE) and every relay OPEN
gets OPEN_ERR 16; HardwareOne then reports "relay off in the app" and does not route through the
phone. RELAY_ON is 1 only while the switch is on *and* a destination is approved.

The P4 finds the phone by a short passive scan for the service UUID, and Android cannot advertise
faster than about every 100 ms, so an attempt can report `phone not found`; just retry.

The service keeps running (notification "BLE relay pipe", with a **Stop** action) until stopped
from the page or the notification. It is a `connectedDevice` foreground service so that it keeps
running with the screen locked.

## Bluetooth surface

| Attribute | UUID | Properties | Permissions |
| --- | --- | --- | --- |
| Service | `b7e10000-6f7d-4b2e-a8c4-3d9f5021c6a0` | primary | — |
| RX (P4 → phone) | `b7e10001-6f7d-4b2e-a8c4-3d9f5021c6a0` | write without response | plain write (+ read, so a read reaches the app and gets 0x06) |
| TX (phone → P4) | `b7e10002-6f7d-4b2e-a8c4-3d9f5021c6a0` | notify | plain read |
| TX CCCD | `0x2902` | — | plain read + write |

- **No SMP.** The app never calls `createBond`/`removeBond`, sets no encryption or MITM permission
  and keeps no P4 address. The console channel and every other bond on the phone are untouched.
  The P4 refuses SMP requests.
- **Advertising:** connectable legacy advertising, `ADVERTISE_MODE_LOW_LATENCY` (~100 ms), flags
  plus the 128-bit service UUID in the primary payload (21 of 31 bytes), no name, no TX power, no
  scan response, no endpoint. It runs while the server is open, the pipe is configured with its
  PSK derived, nobody is admitted, no instance is being retired and no cooldown runs. It is never
  gated on Wi-Fi or the VPN.
- The service is never added or removed while a session is up.

ATT requests (`PipeAttPolicy`):

| Request | Answer | Effect |
| --- | --- | --- |
| RX write command from the admitted peer | none | delivered to its session |
| RX write command from anyone else | none | dropped |
| RX write request (prepared or not) | 0x06 (0x07 for a nonzero offset) | ends the session if from the admitted peer |
| Write request to any other characteristic | 0x06 | none |
| First valid CCCD `01 00` | 0x00 | admission (below) |
| CCCD `01 00` from a second device, during the cooldown or an instance retirement, or before the PSK is ready | 0x11 | none |
| CCCD `01 00` on a link with negotiated MTU < 64 | 0x0d | none |
| CCCD `01 00` again from the admitted peer | 0x0e | session ends |
| CCCD `00 00` from the admitted peer | 0x00 | session ends; nothing more is sent |
| CCCD of any other 2-byte value (`02 00`, …) | 0x06 | session ends if from the admitted peer |
| CCCD of wrong length / prepared at a nonzero offset / malformed write command | 0x0d / 0x0b / none, answered or dropped by the Android stack itself | none: the app never sees it |
| CCCD write command of length 2 from the admitted peer | none | session ends |
| Any read, Execute Write | 0x06 | none |

A write request that reaches a retired server instance gets 0x06 (a CCCD 0x11). None of the
refusals is charged to the cooldown.

## Admission

Android reports every LE link to every GATT server, including links where the phone is the client
(this app's own console link) and other apps' links. A connection is therefore never a candidate.

1. **Admit** on the first valid CCCD `01 00` write request when the negotiated MTU is at least 64,
   no cooldown runs, the PSK is ready and nobody is admitted. The secure channel and HELLO are
   prepared before the answer; the app then answers 0x00, stops advertising and calls
   `server.connect(device, false)` for that device only, so that `cancelConnection` can later drop
   it. HELLO is submitted right after. A failed link-holder `connect` ends the session as a
   transport failure.
2. **Refuse** any other device's CCCD, and any CCCD during the cooldown, with 0x11. MTU < 64 gets
   0x0d. A duplicate, malformed or disabling CCCD from the admitted peer ends that session.
3. **Unrelated links** are never held, cancelled or disconnected.
4. **Resume advertising** after the session's teardown, or when the cooldown ends.

Every admission gets a fresh session token. Callbacks are forwarded only when they come from the
admitted device on the admitted server instance, and the engine drops any event whose token is not
the current session's (shown as "Stale callbacks dropped").

## HW1-PIPE-v1 handshake

The phone initiates, right after its CCCD answer. `PipeSecureChannel` is a new class, wire-identical
to the firmware responder; it does not reuse the console `SecureChannel`.

| Message | Direction | Bytes | Layout |
| --- | --- | --- | --- |
| HELLO | phone → P4 | 50 | `01 ‖ 01 ‖ phonePub(32) ‖ phoneNonce(16)` |
| HELLO_ACK | P4 → phone | 50 (a minimum) | `02 ‖ 01 ‖ devicePub(32) ‖ deviceNonce(16)`; bytes after 50 are ignored |
| CONFIRM | phone → P4 | 19 | `03 ‖ AEAD(kP2D, nonce(0, 0), "ok")` (2 + 16 tag) |
| CONFIRM_ACK | P4 → phone | 19 | `04 ‖ AEAD(kD2P, nonce(1, 0), "ok")` |
| REJECT | P4 → phone | 2 (a minimum) | `05 ‖ reason [‖ more]` (handshake only): `05 02` a failed handshake, `05 04 <version>` another channel version |
| DATA | both | 25 + n | `10 ‖ counter(u64 BE) ‖ ciphertext(n) ‖ tag(16)` |

**Channel version.** Byte 1 of HELLO and HELLO_ACK is the outer channel version, 1
(`hw1phone::kChannelVersion`); version N keys with the label `HW1-PIPE-v<N>`, so a label change is a
version change. The P4 reads it first: a HELLO naming another version, or shorter than 50 bytes (an
app from before the version byte), is answered with REJECT `05 04 01` before any key or pairing
check, with no cooldown, no failed-pairing strike and the phone status `version` (end error 2,
Version). The phone treats that REJECT, and a HELLO_ACK naming another version or too short to carry
one (a firmware from before the byte), as a **version** end: never an authentication failure, no
cooldown, and the page says "The app and HardwareOne speak different phone link channel versions:
update the app or the firmware" (Diagnostics names the device's version when the REJECT carried
it). The version byte stays 1 across 1.x releases.

Key schedule:

- **PSK** = PBKDF2-HMAC-SHA256(secret bytes: the canonical code or the passphrase, salt = ASCII `HW1-PIPE-v1` (11 bytes, no NUL),
  100 000 iterations, 32 bytes). Derived on the runtime thread when the secret loads, before
  advertising, never in a Bluetooth callback.
- **Shared secret** = X25519(fresh ephemeral private key, devicePub), with a fresh 16-byte nonce per
  session. A low-order point or all-zero result is an authentication failure.
- **Keys** = HKDF-SHA256(ikm = shared ‖ PSK, salt = phoneNonce ‖ deviceNonce, info = `HW1-PIPE-v1`,
  L = 64): `kP2D` = bytes 0–31 (phone → P4), `kD2P` = bytes 32–63 (P4 → phone).
- **AEAD**: ChaCha20-Poly1305 (IETF), 16-byte tag, no AAD. The 12-byte nonce is
  `direction(u32 BE) ‖ counter(u64 BE)`, direction 0 = phone → P4, 1 = P4 → phone. Counter 0
  belongs to CONFIRM and CONFIRM_ACK.

**Counters** are unsigned 64-bit, big-endian:

- TX starts at 1 and increases by one per DATA. It never emits 2^64−1: exhaustion is a silent local
  teardown with no cooldown.
- RX accepts a counter only if it is unsigned-greater than the last accepted one (so 0 never is;
  gaps are allowed) and commits it only after the tag verifies. An authenticated 2^64−1 is accepted
  once; the next DATA then fails the strict-increase rule.
- Counters never reset under a key, and there is no resumption.

**Order.** CCCD answer → HELLO → HELLO_ACK → CONFIRM → CONFIRM_ACK verified (established). The P4's
first DATA is counter 1 carrying inner HELLO sequence 0; the phone answers with counter 1 carrying
HELLO_ACK sequence 0. Nothing else is sent before that. Each inner frame (12-byte little-endian
header plus body) travels as exactly one DATA value.

**Deadlines.** Android's 4.5 s runs from its CCCD answer to CONFIRM_ACK, inside the P4's 5 s from
CCCD submission. The inner-HELLO 3 s starts when CONFIRM_ACK verifies; time spent in our own CCCD
answer and link-holder call counts as a local stall, never as the peer's fault. A short wake lock is
taken synchronously before the CCCD answer and the moment a stream's OPEN is admitted, then a
partial wake lock covers the handshake and any teardown; the engine's deadlines and the cooldown
run on `elapsedRealtime`, so they keep counting while the phone is locked.

**Failures.** A crypto or outer-channel failure ends the session silently: no frame is sent, and the
channel wipes its keys. Nothing is ever sent in plaintext after the handshake. Each session's
ephemeral key, shared secret, session keys and counters are wiped at its end. The PSK stays cached
in memory while the pipe is configured and running, and is wiped on a secret change, Forget, Stop
and service shutdown. On the JVM this zeroing is best effort.

## Sizes

The negotiated ATT MTU must be at least 64 before the CCCD. Then `V = min(MTU − 3, 512)` is the
largest GATT value, `P = V − 25` the largest inner frame one DATA carries, and `P − 12` the largest
inner DATA body.

| ATT MTU | V | P | Inner DATA body |
| --- | --- | --- | --- |
| 64 | 61 | 36 | 24 |
| 244 (P4 in G2 mode) | 241 | 216 | 204 |
| 247 | 244 | 219 | 207 |
| 517 (P4 standalone) | 512 | 487 | 475 |

The inner frame header is 12 bytes, little endian: `version 1 | op | stream u16 | seq u32 | len u16 |
flags | reserved`. Flags bit 0 FIRST and bit 1 LAST fragment a control message (DATA carries
neither); bits 2–3 are reserved (sent 0, ignored); bits 4–7 are must-understand. Byte 11 is
reserved (sent 0, ignored).

The inner HELLO is `nonce8 | max_streams 3 | p4_flags | max_value u16 | caps u32`, at least 16
bytes (extra bytes ignored): it must offer 20–512 and exactly three streams. p4_flags bit 0 is
CONSOLE_OFFERED. HELLO_ACK is 24 bytes,
`p4_nonce8 | phone_nonce8 (nonzero) | 3 | phone_flags | chosen u16 | caps u32` with phone_flags
bit 0 RELAY_ON and bit 1 CONSOLE_WANTED, and chooses `min(P, offer)` (at least 20). Everything from
HELLO_ACK on is framed at that size. A HELLO under another inner version byte is answered with the
**version signal** instead, as the phone's first and only frame: exactly
`01 25 0000 00000000 0200 03 00 | 0200` (a stream-0 RESET 2 under a version-1 header), then the
session ends (the P4 counts a version-mismatch strike: "phone app too old: update it"). A HELLO with
the right version byte but another stream count, or a pre-1.0 P4's 12-byte HELLO (no capability
word), is BAD_PROTOCOL.

**Capability word.** Bit 0 is relay streams, bit 1 the console stream; unknown bits are ignored and
each side uses the AND of both words (`PipeSession.caps`). The P4 announces 3. The app announces
relay always and console when the session has a console endpoint (always in the app; a session
built without one, as in some tests, announces 1). Without the common relay bit the P4 reads
RELAY_ON as 0 and opens no relay stream; the phone mirrors it: a relay OPEN gets OPEN_ERR 16
without admission. Without the common console bit the P4 reads CONSOLE_WANTED as 0; the phone reads
CONSOLE_OFFERED as 0 and answers a console OPEN with 16. The common word is in the stats
(`PipeStats.caps`, the P4's own in `deviceCaps`) and the counters log line.

**LINK_STATE** (op 0x32, stream 0, at least 4 bytes; byte 0 is the flag byte, bytes 1–3 are
ignored) goes both ways after READY; before READY it is a protocol error. The phone sends its own
when its flags change (the relay switch, the destination, CONSOLE_WANTED) and after an OPEN_ERR 16
or its own console CLOSE, at most once a second from queue time; an unsent one takes the newer
flags in place. Of the P4's, only the known bit (CONSOLE_OFFERED) is kept. On another stream it is
BAD_PROTOCOL.

### Extension rules

Firmware 1.0 added these without changing the version byte (additions never change it):

- **Sizes are minimums.** Each message is read up to the fields the app knows; bytes after them are
  ignored: OPEN_OK, CREDIT, FIN, LINK_STATE, PING, PONG ≥ 4 (PONG echoes PING's first 4 bytes);
  OPEN_ERR, RESET, CLOSE ≥ 2; CLOSE_ACK ≥ 0; OPEN ≥ 8 + host length; HELLO ≥ 16. The version
  signal (stream-0 RESET 2) may be longer too. The phone itself always sends the exact sizes.
- **Unknown bits** in the flag bytes (HELLO byte 9, HELLO_ACK byte 17, LINK_STATE byte 0) and the
  capability word are ignored, **except the must-understand bits**: 0xC0 in a flag byte and 0xF0
  in the header flags. One of those set fails the session with **19 MUST_UNDERSTAND**: after
  HELLO_ACK the phone sends the stream-0 RESET 19 and disconnects; before it (a HELLO with 0xC0)
  it just disconnects. The phone never sets one. When the P4 refuses a phone's must-understand bit
  it drops the link without a RESET and shows `app newer`.
- **UNSUPPORTED** (op 0x33, stream 0, one control message, body ≥ 4: `op u8 | 0 | stream u16`).
  After READY a whole control message (FIRST..LAST, ≤ 272 bytes) with an op the app does not know,
  on any stream id, is answered with UNSUPPORTED naming it and skipped; the session stays up. An
  unsent UNSUPPORTED takes the newest op in place, so a flood never fills the control queue. The
  P4's UNSUPPORTED is counted (`PipeSession.peerUnsupported`) and never answered. Before READY an
  unknown op is still BAD_PROTOCOL.
- **Unknown codes.** A nonzero code the app does not know in a stream RESET or the stream-0 RESET is
  a failure without a name (`PipeError.OTHER`, shown as "other"; the raw number is kept in
  `PipeSession.errorCode`, `PipeEnd.code` and the log's `end_code`), never a protocol error; code 0
  there is BAD_PROTOCOL. An unknown CLOSE reason (relay > 1, console > 5) is accepted, answered
  with CLOSE_ACK and ends the stream as closed with an error (the console endpoint gets the
  number).

Before every submit the app checks `value ≤ min(MTU − 3, 512)` and the inner frame against the
limit in use. A violation ends the session locally without submitting: the stack would otherwise
truncate the value silently and still report success.

## Notifications

`onNotificationSent` reports the local enqueue only. Nothing later says the value was transmitted,
received or acted on.

- **One outstanding.** The next notification goes only after the previous completion *and* at
  least 30 ms after the previous submission. 130 ms survives only as a legacy test scenario.
- **Status 0 or 0x8f** (congested, message accepted) = queued locally. Neither is proof of
  delivery.
- **Terminal, with no replay and no RESET:** any other status; a non-SUCCESS return;
  `ERROR_UNKNOWN`; an exception; no completion within 2 s of the submit call. The 2 s starts just
  before the call, so it includes time blocked in the binder; the watchdog thread enforces it even
  if the call never returns, and a SUCCESS returned after it is still terminal. A late return or
  callback never revives a session.
- **A disconnect is terminal** even when a completion arrived just before it.
- **Receipt** shows only in the P4's authenticated responses (its inner sequence, OPEN, CREDIT,
  CLOSE_ACK, PONG). Even those do not prove delivery or execution at the relay, and TCP acceptance
  is not execution.

## Server instances and retirement

A completion carries no operation ID, so a token alone cannot prove which submission it belongs to.
Isolation comes from the server instance (FW-5):

1. Every `openGattServer` gets a fresh instance with its own callback object and numeric ID.
   Callbacks reaching a retired or replaced instance are dropped.
2. An instance has at most one unsettled submission over its whole life. A submission is settled
   by its completion (any status), or by a definite refusal before anything reached the stack: a
   non-SUCCESS other than `ERROR_UNKNOWN`, `IllegalArgumentException`, `NullPointerException` or
   `SecurityException`.
3. A session that ends with a submission unsettled (deadline, `ERROR_UNKNOWN`, a dead binder, a
   disconnect with no completion, or no completion within 300 ms of the teardown) **retires** its
   instance. The app stops advertising, cancels the link, waits for its disconnect callback (at most
   2 s), closes the server, opens a new instance, adds the service and only then advertises again.
   CCCDs during that time get 0x11.

A late callback or a delayed send can therefore never touch a later session's frame, even on a new
connection to the same P4. The cost: re-adding the service sends Service Changed to any other peer
still connected. It happens only after an ambiguous failure, and only once the P4 link is gone.

A failed `openGattServer`, `addService` or advertising start is retried with backoff (2 s, 5 s,
15 s, then every 30 s), checked once a second.

## Session ends, cooldown and RESET

Every session end has one kind, which decides the cooldown and whether an encrypted RESET is
allowed:

| Kind | Causes | 30 s cooldown | Encrypted RESET |
| --- | --- | --- | --- |
| Authentication | A HELLO_ACK of the wrong type or out of phase; a malformed, wrong-size or out-of-phase CONFIRM_ACK; X25519 failure; CONFIRM_ACK tag failure or plaintext other than `ok`; a received `05 xx` other than `05 04` during the handshake; after establishment any outer error (bad tag, counter not increasing, wrong type byte, value shorter than 25); the P4 letting the 4.5 s handshake expire | charged | never |
| Transport | Disconnect, Bluetooth off, the CCCD rules above, failed link-holder `connect`, notification refused/failed/uncertain/late, oversize value, TX counter exhaustion, event backlog, a handshake expiry after a local stall | no | never |
| Protocol | Authenticated inner failure: bad frame, sequence or flow, inner HELLO (3 s), reassembly (2 s), PONG (5 s), console CLOSE_ACK (2 s) or session silence (150 s) deadline, the P4's own stream-0 RESET, the version signal | no | when safe, never answering the P4's RESET or after the version signal |
| Version | The P4's REJECT `05 04 <version>`, or a HELLO_ACK of another outer channel version or shorter than 50 bytes (checked before any key work) | no | never |
| Cancelled | Stop, Forget, secret change, service shutdown | no | RESET 18 (PAUSED, the ordinary "phone is stopping" end) when safe |

**Silence watchdogs.** The P4 PINGs after 60 s idle, so a live link is never quiet for long: no P4
value for 75 s ends the link (transport end, no RESET, disconnect), and no P4 inner frame for 150 s
fails the session (DEADLINE) as a backstop.

**Cooldown** (R14). One global window of 30 s on `elapsedRealtime` (it counts through sleep),
charged once per failed attempt, before the admission slot is freed, and never shortened by a
later charge. While it runs, advertising is off and every CCCD gets 0x11. Saving a new secret
clears it. Android never sends REJECT. A handshake expiry is charged only when the stage was
waiting on the P4 and Android's own steps were done: CCCD answered within 1 s, each handshake
notification completed within 1 s of its submit, nothing outstanding (A-5). The page says
"Authentication failed or timed out", never "wrong passphrase", because a wrong key and a peer
stall look the same.

**Encrypted RESET** (R7). A best-effort stream-0 RESET is sealed as one more DATA only when the
channel is established, HELLO_ACK's notification has completed, no submission is outstanding or
unsettled, the link is not known to be down, the inner sequence is not exhausted, and the end is
not the P4's own RESET. It goes out after the usual 30 ms gap; the app then disconnects about
200 ms after the stack takes it and never waits for it to arrive. Every teardown ends with
`cancelConnection` on the held link unless the link is already down.

## Streams

Three slots by class, one increasing stream-ID space: slots 0 and 1 relay, slot 2 the app console
(OPEN address type 4, port 1, no host; see [App console stream](#app-console-stream)). The control
queue holds 13 messages (3 slots × 3 + PING, PONG, LINK_STATE, UNSUPPORTED); a 14th is
NO_RESOURCES. CREDIT, PONG, LINK_STATE and UNSUPPORTED are snapshots: an unsent one takes the newer
value in place.

- **At most two relay streams.** A relay OPEN while RELAY_ON is 0 gets OPEN_ERR 16 (and a LINK_STATE
  with the current flags); a third gets OPEN_ERR 9 without admission. OPEN order: relay on → free
  slot → allowlist (byte-exact type/host/port) → VPN present → connect-thread cap, all before any DNS or
  TCP. Then one VPN-network DNS resolution (DNS names only; the first answer the tunnel routes), a
  route check, a socket bound to the VPN network, and **one** connect. DNS plus connect is bounded at
  2.5 s from the reassembled OPEN (the agreed ceiling is 3 s). OPEN_OK only after the TCP connect; no
  retry, no second address.
- **IDs** are nonzero and strictly increasing; gaps are allowed and skipped IDs are retired. A
  non-OPEN frame for an ID above the high-water mark is a session error. Only inner sequences are
  contiguous (the inner 32-bit sequence stops at 0xFFFFFFFE).
- **Flow control:** 4 KiB ring per direction per stream. A relay OPEN_OK grants 1024, the console's
  4096; every credit to the P4 is `consumed + 4096` (Q11), decided at each send opportunity once it
  is at least 512 bytes past the last grant or 100 ms after it (so the first CREDIT, 4096, follows a
  relay OPEN_OK at once). *Consumed* means accepted by a TCP write (relay) or handed to the console
  endpoint (console, at once). Grants from the P4 above `sent + 4096` or below a previous grant are
  flow errors.
- **Ends:** TCP EOF → FIN with the exact byte count after all DATA; the P4's FIN →
  `shutdownOutput()` after queued writes. The P4's CLOSE (known reasons: relay 0 and 1, console
  0..5; any other is a close with an error) gets CLOSE_ACK and purges anything queued for that
  stream; no OPEN_OK or OPEN_ERR follows it. A CLOSE for an ID the phone refused, reset or retired
  gets CLOSE_ACK for any reason. Android never
  CLOSEs a relay stream; it may CLOSE the console and then needs CLOSE_ACK within 2 s.
- **PING** only while an accepted relay stream is open, after 5 s without a P4 frame; PONG is due
  within 5 s. The P4's own PINGs (5 s with a relay open, 60 s idle) get PONG at once.

| Code | Name | Sent by Android when |
| --- | --- | --- |
| 1 | BAD_PROTOCOL | malformed or out-of-order frame (session RESET); console stream RESET for a malformed record |
| 2 | UNSUPPORTED_VERSION | the version signal only (a HELLO under another inner version byte) |
| 4 | TARGET_DENIED | OPEN_ERR: destination is not the approved one. RESET/OPEN_ERR: streams ended by a destination change |
| 5 | VPN_UNAVAILABLE | no VPN covering this app, Network permission off, socket bind refused, tunnel has no DNS server it routes (DNS names), resolved address not routed; streams ended by VPN loss or a route change |
| 6 | DNS_FAILED | resolution through the VPN failed |
| 7 | CONNECT_FAILED | TCP connect failed |
| 8 | CONNECT_TIMEOUT | DNS + connect over 2.5 s |
| 9 | BUSY | both relay slots live, or a second console |
| 10 | NO_RESOURCES | four connect attempts (live plus abandoned DNS lookups) outstanding; control queue full |
| 11 | TCP_IO | stream RESET: socket read/write failed (the other stream survives) |
| 12 | FLOW_VIOLATION | DATA beyond credit, bad CREDIT |
| 13 | DEADLINE | reassembly, PONG, console CLOSE_ACK or 150 s silence deadline (an inner-HELLO timeout ends silently: no HELLO_ACK went out) |
| 16 | SERVICE_OFF | OPEN_ERR: a relay OPEN while RELAY_ON is 0, a console OPEN while CONSOLE_WANTED is 0 |
| 17 | UNSUPPORTED | OPEN_ERR: a console OPEN on a port other than 1 |
| 18 | PAUSED | session RESET on Stop, Forget, secret change, shutdown (the ordinary end) |
| 19 | MUST_UNDERSTAND | session RESET: the P4 set a must-understand bit (header flags 0xF0, flag byte 0xC0) this app does not know |

Code 3 (NOT_AUTHORIZED) appears only locally, as the last-end reason after a REJECT `05 02`; code 2
(version) is also the last-end reason of a version end; 14
(cancelled) and 15 (display priority) are the P4's. A received code above 19 is "other". Every OPEN_ERR
goes before OPEN_OK, and no DATA is sent on a stream before its OPEN_OK, so no HTTP byte has passed
the phone when one is sent.

## App console stream

Slot 2 carries the app console when both sides want it: the P4 offers it (CONSOLE_OFFERED, only with
a secret from `phone pair new` and `bleconsole on`) and the phone wants it (CONSOLE_WANTED). The
P4 opens it (`OPEN limit 4096, port 1, type 4, no host`); the phone answers OPEN_OK 4096, or
OPEN_ERR 16 (not wanted, followed by a LINK_STATE), 17 (port ≠ 1) or 9 (a second console). Credit
is 4096 each way; FIN on the console is a protocol error.

Records (`PipeRecords`, a port of `BLE_PhonePipeConsoleCore.h`): `type u8 | flags u8 (bit0 MORE) |
len u16 LE | payload`. From the P4: INFO 0x01 (first and once: `{"v":1,"fw","model","line":511,
"bin":489,"auth":true,"resume":false}`), TEXT 0x02 and BLOB 0x03 (≤ 1024 per record, MORE chains ≤
4608), CARD 0x04, MIRROR 0x05, ABORT 0x06 (cuts the open chain), TICKET 0x07 reserved. From the
phone: COMMAND 0x81 (one CLI line, 1–511 bytes), BINARY 0x82 (one OTA frame, 13–489 bytes,
starting `00 'HW1OTA' 01`), RESUME 0x83 reserved. Unknown types are skipped. A malformed record
from the P4 ends the stream with RESET 1.

Closing: the P4 CLOSEs with 1 (error, it reopens after a backoff), 2 (renewed, at once), 3 (console
turned off on the device; once offered again), 4 (not wanted; once wanted again) or 5 (signed out
by the device). The phone may CLOSE it itself (reasons 0–5) and must get CLOSE_ACK within 2 s;
while CONSOLE_WANTED stays on the P4 then reopens after 2, 5 and 10 s (BLE_PhonePipeConsole.cpp
`settle`). To stop the console, clear CONSOLE_WANTED: the P4 closes with 4.

`PipeConsole` (one instance, `PhonePipe.console`) is the endpoint: `state` (OFF / NOT_OFFERED /
OPENING / OPEN), `info` (the INFO fields), `events` (Opened, Text, Blob with its `enc:"raw"` header,
Card, Mirror, Abort, Ended), `sendCommand` / `sendBinary` (queued whole into the 4 KiB window as the
P4's credit frees room, a bounded outbox for the rest), `close(reason)` and `setWanted`. Queued
records die with their stream and are never replayed.

### The app's console on the stream

`ble/PhoneLinkConsole` runs the app console on it, under the same transport-independent logic as
the direct connection (`ble/ConsoleCore`: card interception, captures and their failure
attribution, sign-in tracking, the watchdog, binary bodies, counters). `BleManager` uses one link
at a time: attaching to the stream ends a direct connection and a direct connect (or SCAN) lets the
stream go. CONSOLE_WANTED is on only while the app's console is attached.

| Stream | App |
| --- | --- |
| TEXT (one per reply: result, its output lines, a session notice) | the line pipeline of a decrypted Secure Channel message |
| BLOB + its `enc:"raw"` TEXT header | the `fileread … bin` body, then the header (an orphan BLOB is dropped) |
| CARD (bare JSON) | a notification card |
| MIRROR (`outble`, `blesend`) | console lines only: never a capture's reply, never the sign-in |
| ABORT of a TEXT chain | the armed capture ends as timed out (its page re-asks); a plain reply's partial lines are shown as cut |
| ABORT of a BLOB chain | nothing: the device answers the same `fileread` in base64 |
| COMMAND | one command line, at most INFO `line` (511) bytes; a newline is sent as a space |
| BINARY | one OTA frame; chunk = INFO `bin` − 12 = 477 B. Frames and the `otawrite status` checkpoint share one ordered queue that waits for credit (never drops on FULL) |

The pipe's encryption makes the session confidential to the device (`bleSessionConfidential`), so
file verbs, `bin` reads and OTA work without Secure Channel v1 or `blesecret`. Each stream starts
signed out; its end (any CLOSE, a RESET, the link going down) signs out and unwinds captures, and
the normal auto-login runs on the next open. "Open the console when the phone link is up"
(`PipeStore.consoleAuto`, default on, on the phone link page) attaches automatically when the
device offers the console, unless the app is connected directly; "Detach console" (Devices page)
clears CONSOLE_WANTED and keeps the link and relay up, and no automatic attach follows until the
link offers the console anew.

## Configuration changes

**Destination only** (FW-3). *Change destination* keeps the secure channel. The runtime thread is
the single owner: it swaps the allowlist that OPEN admission reads and bumps the target generation;
under the engine lock every live stream ends (OPEN_ERR 4 until its OPEN_OK has started going out, RESET 4 after), its
ring buffers and every not-yet-started control frame for it (OPEN_OK, CREDIT, FIN) are dropped so
nothing but that RESET is sent for it again, and its socket is closed. Each
socket result carries {session generation, target generation, stream ID}; a mismatch is dropped
and the socket closed.
Stream IDs are never reused, so the P4 must OPEN a new ID for the new destination, and no old byte
can reach it. The stream-ID high-water mark, outer counters and inner sequences carry on. While
the pipe is stopped the stored destination is simply replaced.

**Relay switch and destination** change RELAY_ON only: the session stays up and the P4 gets a
LINK_STATE; streams already open are not ended by the switch (the P4 stops opening new ones).

**Authority changes** end the session: a new secret (the old PSK stops admitting and advertising
at once, then best-effort RESET 18 and disconnect; the new PSK is derived and only then is the
cooldown cleared), Forget and Stop. Change the secret on both sides; on the P4, `phone secret` and
`phone pair new` stop its link and clear its enrollment, so pair again there.

**Forget** deletes this phone's secret, destination and last-authenticated time, and stops the
pipe. It cannot remove anything stored on the P4: run `phone forget` (and `phone secret clear`)
there if you no longer want it.

## Link secret: pairing code or passphrase

`PipeSecret.normalize` accepts only what the P4's `phone secret` command (BLE_Server.cpp
`phoneSecretCommand`) stores, so both sides derive from the same bytes.

**Pairing code** (`PipePairCode`, a port of `BLE_PhonePairCode.h`): 16 symbols of
`0123456789ABCDEFGHJKMNPQRSTVWXYZ`, 15 data symbols and a check symbol over GF(2^5) (x^5 + x^2 +
1), so any single wrong symbol or swap of two is rejected. Entry is forgiving: outer ASCII
whitespace trimmed (CR/LF included, for a pasted code), case folded, `-` and space dropped anywhere,
I/L read as 1 and O as 0; any other byte means "not a code". A valid code (at most 128 bytes after
the trim, as the device checks first) is stored and fed to PBKDF2 as its 16 canonical uppercase
symbols, exactly as the device stores it; the device canonicalises code-shaped `phone secret`
input the same way. A code from `phone pair new` gives relay and console; the same code typed with
`phone secret` gives the relay only (the device marks only its own codes). A 16-symbol entry whose
check symbol does not match is refused as a mistyped code.

**Passphrase**, for anything that is not a code. Checks, in order:

1. Reject U+0000, CR or LF anywhere (the serial console cannot enter them), and any unpaired
   surrogate.
2. Encode as strict UTF-8.
3. Trim outer bytes in {09 0A 0B 0C 0D 20} only (C-locale `isspace`, never Kotlin `trim()`).
   Interior bytes are kept: tab, VT, FF, spaces, quotes and non-ASCII.
4. Empty → "Enter a passphrase."
5. 10–128 bytes. Lengths are UTF-8 bytes, as the firmware counts them; accented letters and emoji
   take 2–4 each.
6. At least one byte from each ASCII class: upper `A–Z`, lower `a–z`, digit `0–9`, and punctuation
   (0x21–0x2F, 0x3A–0x40, 0x5B–0x60, 0x7B–0x7E). Bytes ≥ 0x80 count toward the length but belong to
   no class.

PBKDF2 runs over exactly the resulting bytes. The page shows which kind is stored ("pairing code"
or "passphrase (relay only)"), never the value. Refusal messages never contain the input, and the
field is masked by default and never saved in instance state. The P4 itself checks byte length
only (it does not validate UTF-8) and a settings restore there bypasses its policy, so a P4 secret
outside these rules may be impossible to enter on Android; the app never claims otherwise.

## Storage

| Item | Where |
| --- | --- |
| Link secret (the normalised bytes: a canonical code or the passphrase) | `SecretBox` alias `hw_pipe_key` |
| Approved destination (`{"v":2,"type","host","port"}`) | `SecretBox` alias `hw_pipe_config` |
| `enabled`, relay switch, last authenticated time, secret/destination versions | plain app preferences |

- Each `SecretBox` is a separate non-exportable AES-256-GCM Keystore key (StrongBox when present).
  The pipe shares no key with the console passphrase or the login credentials.
- **No P4 address and no P4 enrollment marker** are stored. "Last authenticated pipe: <time>" is
  the wall-clock time of the last local READY, not a claim that the P4 stored anything.
- **Migration.** A record from the earlier bonded design (alias `hw_pipe_enrollment`) is read once:
  only its destination is kept (re-validated as an OPEN target), and its address and time are
  dropped with it. The secret has to be entered.
- **Readable while locked after the first unlock.** The keys need no unlocked device and no user
  authentication, deliberately, so a restart while the phone is locked can still serve. Before the
  first unlock after a reboot, nothing runs.
- `allowBackup="false"`, and the Keystore keys do not survive backup or device migration anyway.
- The destination is shown only on the pipe page; the notification and logs never contain it.

## VPN loss

Losing the VPN does not end READY (F5). The app closes the affected sockets and ends their
streams (RESET 5 when open, OPEN_ERR 5 while connecting), keeps the authenticated idle pipe, and
advertising is not affected. Until a route returns, every new OPEN gets OPEN_ERR 5 before any DNS
or TCP; nothing is buffered for later. The status reads "Ready · relay network unavailable" (also
when the GrapheneOS Network permission is off). When the same VPN network's routes change, each
stream whose address the tunnel no longer routes is reset with 5. Dropping the pipe instead would
cost the P4 its reconnect backoff after the VPN returns.

## Lifecycle and recovery

The pipe stays **enabled** through transient problems; only Stop and Forget disable it (FW-1). No
restart or recovery-latency guarantee is claimed.

| Event | What the app does | User action |
| --- | --- | --- |
| Phone reboot | `PipeBootReceiver` on `BOOT_COMPLETED` starts the service if enabled; that broadcast comes after the first unlock | Unlock once after every reboot, including GrapheneOS auto-reboot |
| App update | `MY_PACKAGE_REPLACED`, same start | None |
| Process death | Sticky restart if enabled. If Android refuses the background start, the pipe stays enabled and a "BLE relay pipe paused — Tap to resume" notification is posted | One-time: battery **Unrestricted**. Otherwise tap the notification or open the app |
| App opened | An enabled, configured pipe restarts without a Start tap (Nearby devices granted) | None |
| Bluetooth off → on | The session ends at TURNING_OFF/OFF and the server and advertiser close; ON reopens them | Turn Bluetooth back on |
| Nearby devices withdrawn | Paused: server closed, still enabled; resumes within about a second of the grant | Grant it again |
| VPN down → up | READY kept, OPEN_ERR 5 meanwhile (above) | Always-on VPN, with this app not excluded |
| Locked / Doze, idle READY | Foreground service keeps network access; handshake wake lock; suspend-inclusive clocks | None |
| Stop (page or notification) | Disabled; best-effort RESET 18 (PAUSED); everything closed | Start again |
| Force stop / Task Manager stop | Nothing runs until the app is opened, then an enabled pipe resumes | Reopen the app |
| Battery "Restricted" | Android stops the service in the background; the pipe stays enabled, the page shows the stop and the "Tap to resume" notification is posted | Do not choose it. Otherwise open the app (or tap the notification) to resume |

Notes:

- Restarts after process death take at least 1 s, longer under memory pressure, may wait until a
  locked phone next wakes, and a crash loop pushes them out to 30 min (AOSP source, not measured).
  Tap-to-resume is a visible fallback, not a pass.
- If the GrapheneOS Bluetooth timeout is on, Bluetooth turns off when no GATT device is connected
  and nothing turns it back on. Leave it off.
- A 5 s wake lock is taken synchronously when a session is admitted and when a stream's OPEN is
  admitted; the partial wake lock then covers admission until READY and any teardown (capped at
  15 s), and live streams (capped at 10 min, re-taken only if stream bytes moved or a new stream
  opened).

## Status wording

The page and the notification use the same line (`PhonePipe.summary`):

| Shown | Meaning |
| --- | --- |
| Off / Off · not configured | Not running (or the reason it did not start) |
| Not configured | No pairing code or passphrase |
| Paused · allow the Nearby devices permission / Paused · Bluetooth off | A Bluetooth prerequisite stops the BLE service; still enabled |
| Waiting for HardwareOne | Advertising |
| Authenticating | A candidate is admitted; HW1-PIPE-v1 handshake running |
| Secure channel up | CONFIRM_ACK verified; HELLO_ACK not yet completed locally |
| Ready (phone side) | HELLO_ACK's notification completed locally; the P4 has not sent an OPEN this session |
| Ready / Ready · N streams | The P4 has sent at least one OPEN this session |
| Linked · relay off in the app | READY with RELAY_ON 0 (switch off or no destination); HardwareOne's own status says "relay off in the app" |
| … · console open | Suffix while the console stream is open |
| … · relay network unavailable | Suffix while no VPN covers the app or the Network permission is off (relay on) |
| The app and HardwareOne speak different phone link channel versions: update the app or the firmware | The last session ended on the outer channel's version byte (REJECT `05 04`, or a HELLO_ACK of another version); HardwareOne's status shows `version` ("phone app speaks another link version"). No cooldown |
| HardwareOne speaks another phone link version: update the app or the firmware | The last session ended with the version signal (HardwareOne shows "phone app too old: update it") |
| The device uses a link feature this app does not know: update the app | The last session ended with 19 MUST_UNDERSTAND (either side), until a session is ready again |
| Authentication failed or timed out · retry in N s | Cooldown running |

READY is local readiness: it does not prove the P4 consumed HELLO_ACK or committed anything.
"Relay reachable" is never a state.

Diagnostics (endpoint-free): Bluetooth and advertising state, session stage, VPN covering this
app, cooldown seconds, session id (corr, as `relay status` prints it), relay announced, console
offered / open, ATT MTU / inner frame, sessions, live relay streams, OPENs this session /
connected, frames in/out, bytes to relay / to device, last OPEN → OPEN_OK time, OPEN_ERR and stream
RESET counts by code, the last session end (kind · error and code, named as the firmware's
`endReasonId` names them: `protocol (1)`, `version (2)`, `paused (18)`, …; an unknown code shows as
"other" with its number in `PipeStats.lastErrorCode`; a version end adds what each side speaks,
`PipeStats.deviceChannelVersion` from the REJECT), the common capability word and the
UNSUPPORTED counts (`PipeStats.caps`, `deviceCaps`, `unknownOps`, `peerUnsupported`) and stale
callbacks dropped.

## Android and platform limits

These are facts about public Android APIs and the Bluetooth stack (targetSdk 35), not choices.

1. **Completion is local enqueue.** There is no "transmitted" event, values between MTU − 3 and
   512 are silently truncated and reported as success, and nothing enforces one outstanding
   notification; the app does that itself.
2. **Every LE link is reported** to every GATT server, so admission happens on the CCCD write, never
   on connection.
3. **Shared GATT database.** Any app adding or removing a GATT service sends Service Changed to every
   connected peer, which ends the P4's session; the P4 reconnects on its own schedule. Instance
   retirement does the same, which is why it waits for the P4 link to go first.
4. **`cancelConnection` is unreliable** for links the P4 opened, hence the link-holder `connect`.
   After the app process dies, the stack sends Service Changed and drops the held link about 4 s
   later (Android 17; inferred from source, to be measured).
5. **First advertiser wins** (A-8). The P4 tries the first phone advertising the UUID; a second
   phone running the pipe would be tried, fail authentication and trigger the cooldown. Documented
   v1 limitation.
6. **Advertising is probabilistic** against the P4's short passive scan, so a scan can miss the
   phone.
7. **VPN app and lockdown cannot be verified.** A normal app cannot identify the VPN app or read
   always-on/lockdown state, so the page says "VPN covering this app", not "WireGuard". What the app
   enforces: a VPN network that covers it, sockets bound to it before any lookup, DNS only when the
   tunnel routes its DNS servers, a route check on the chosen address, stream teardown on loss or
   replacement and a per-stream re-check on route changes. A Private DNS hostname server cannot be
   checked.
8. **DNS lookups cannot be interrupted.** A lookup still running at the OPEN deadline is abandoned
   (OPEN_ERR 8); with four connect attempts outstanding, further OPENs get OPEN_ERR 10.
9. **Background starts are restricted.** A background restart can be denied; the boot/update
   broadcasts and a notification tap carry a temporary allowance, and battery Unrestricted makes
   the sticky restart allow-listed.

## Qualification — results (2026-10-17)

Run with app 2.7.0 on a Pixel (GrapheneOS, Android 17) against a HardwareOne P4 whose firmware
includes the stage-4 pipe, the phone-reconnect fix and the MTU-after-discovery fix, in G2-client
and phone-client mode (the Bluetooth roles of that firmware; 1.0 has one client role for glasses,
ring and phone). These results predate phone link v2 and the console stream; none of this has been
repeated with firmware 1.0 yet.

**Passed:**
- **Enrollment and the secure channel.** MTU and inner frame were 244 / 216 in G2-client mode and
  517 / 487 in phone-client mode, with the same session ID on both sides.
- **Chats carried by the phone** with the P4's Wi-Fi down, including with the phone on mobile data
  through the VPN.
- **Clean failures:**
  - VPN off: OPEN_ERR 5, and the session stays up.
  - VPN connected but its server unreachable: connect timeout in under 3 s.
  - A reply cut off by Bluetooth off: recorded as failed after send, and never replayed.
  - A wrong passphrase: each attempt fails authentication, with a 30 s pause between attempts.
- **Automatic recovery,** with no user action except where noted:
  - phone Bluetooth off and on;
  - P4 reboot;
  - phone reboot (after the first unlock);
  - app crash, with battery Unrestricted and with Optimized;
  - app update;
  - Force stop and Task Manager stop (on the next app open);
  - swipe from recents;
  - light and deep Doze;
  - battery Restricted: Android stopped the service after about 5 min, and opening the app resumed it.
- **A final run of 40 Bluetooth off/on cycles:** 40 of 40 reconnected.

**Measured:**
- **Reconnect** after phone Bluetooth comes back: about 8–9 s while the P4's Wi-Fi is idle, and about
  11–13 s while it is associated.
- **Connection setup** is 4–8 s, mostly GATT discovery of the phone's whole database, which runs at
  about half speed under Wi-Fi/Bluetooth coexistence on the P4.

**Not yet covered:**
- an overnight soak;
- a shielded silent loss (the stale-READY window);
- a real low-memory kill;
- two concurrent streams;
- glasses, ring and phone connected together;
- more than one advertising phone;
- everything new in phone link v2: the relay switch, pairing-code admission, the console stream
  (console, captures and OTA over it) and relay plus console together.

The procedure below is the checklist the run followed.

Record for every run: APK SHA-256 (`shasum -a 256` of the exact file installed), app source
(`git rev-parse HEAD` plus `git status --short`), application ID, phone model and OS build number,
VPN app version, lockdown on/off, battery mode, firmware build and image SHA-256, and for the
lifecycle cases `ApplicationExitInfo` and restart times. Never record endpoints, addresses,
passphrases or content.

**FW-6 hardware acceptance** (run, see above), in both P4 client modes, after one-time provisioning, enrollment and
enablement, with no setup commands between requests:

1. Reboot the P4 with glasses off → automatic idle READY while Wi-Fi serves a chat (phone counters
   unchanged).
2. Disable the P4's Wi-Fi → the next chat uses the phone (OPENs and byte counters move).
3. With phone use established, make Wi-Fi available and turn phone Bluetooth off → the next chat
   uses Wi-Fi. Test a new request right around Bluetooth-off (the stale-READY window), and
   separately a controlled silent loss (RF shielding or range, waiting out the supervision timeout).
4. Turn Bluetooth back on → automatic return to idle READY; time it.
5. Record non-sensitive path/outcome/stream counts; tell requests interrupted after sending from new
   ones; never manufacture a pass by replaying an uncertain mutation.

**Android lifecycle cases** (android-002 §3):

6. READY idle while locked for at least 10 min, then the FW-6 switching.
7. Process kill while locked, with battery Optimized and with Unrestricted.
8. Phone Bluetooth toggle.
9. VPN toggle: READY kept, "relay network unavailable", OPEN_ERR 5, normal service once the tunnel
   returns.
10. Phone reboot plus unlock.
11. App update (`adb install -r`).

**Also to measure:** the 30 ms gap with one notification outstanding, with glasses off and
separately under G2 traffic (P4 queue high-water mark, handshake duration); CCCD answer time and
handshake duration against the 4.5 s / 5 s caps; OPEN → OPEN_OK margin (diagnostics) and OPEN_OK →
first TLS application data; app death → Service Changed → P4 session end; wrong passphrase on
either side (authentication end, 30 s cooldown); MTU 64 and 244/517; two concurrent streams; a
destination change mid-session; negotiated connection parameters on repeated idle reconnects; a
second advertising phone if one is available.

## Side-by-side test build

```bash
./gradlew assembleDebug -PpipeTest
```

This builds `app/build/outputs/apk/debug/app-debug.apk` as a separate app,
`com.hardwareone.console.pipetest` (version name suffix `-pipetest`), so the everyday
`com.hardwareone.console` install and its data are untouched. The test install has its own
link secret, destination, Keystore keys, permissions and battery setting; set them up separately,
and make sure a per-app VPN configuration includes its package name. Run the pipe in only one
install at a time: both would advertise the same service UUID, and the P4 takes the first it finds.


## Qualification log

The pipe writes one JSON object per line to app-private storage (`files/pipe/qualification.jsonl`,
rolled over at 512 KiB), exported from the pipe page (**EXPORT LOG**) and cleared with **CLEAR LOG**:

| Line | Fields |
| --- | --- |
| `run` | `elapsed_ms`, `app`, `last_exit` (one per service start; the previous process's ApplicationExitInfo reason, code, importance and time, no description) |
| `session` | `corr`, `ready_ms`, `end_ms`, `end_kind`, `end_code`, `authenticated`, `unsettled`, `stale_callbacks`, `retired_instance_callbacks` |
| `stream` | `corr`, `id`, `open_to_result_ms`, `result` (`open_ok` / `open_err:<code>` / `none`), `end` (`close:<0..5>` / `reset:<code>` / `session_end` / `none`), `bytes_to_p4`, `bytes_from_p4`, `peer_reset`, `peer_close` (relay and console streams alike) |
| `counters` | written at export: per-code OPEN_ERR and RESET counts and session totals for the running pipe, `last_end_code` (the raw code, also for "other"), `caps`, `device_caps`, `unknown_ops`, `peer_unsupported` (the current session) |

`corr` is the P4's pipe HELLO nonce as wire-order hex, the same string the P4's `relay status`
prints as `corr=` (`relay=on|off|unknown corr=<16 hex>`) and its `LLM_PATH` records carry; the pipe page's Diagnostics show the current one ("Session id (corr)").
Times are `elapsedRealtime`, so match the two sides by `corr` and stream id. No line holds an
endpoint, address, passphrase or content.
## Tests

```bash
./gradlew :app:testDebugUnitTest --tests 'com.hardwareone.console.pipe.*'
```

The JVM tests in `app/src/test/java/com/hardwareone/console/pipe/`, all passing. The firmware
fixtures under `app/src/test/resources/pipe/` are byte-for-byte copies of hardwareone-idf
`tools/ble_secure/fixtures/` (each test checks its SHA-256): `phone_pipe_v2_sessions.json` (X1),
`phone_pipe_v2_negative.json` (X2), `phone_pipe_v1_passphrase.json` (X3, the `phone secret`
copy), `phone_console_v2_records.json` (X4) and `phone_secure_channel_v1_pipe_v2_vectors.json`
(the MTU-247 golden transcript).

| Suite | Tests | Covers |
| --- | --- | --- |
| `PipeSecureChannelTest` | 30 | the firmware's MTU-247 JSON fixture byte for byte (HELLO, CONFIRM, both DATA values, key schedule recomputed independently), every applicable case of the firmware's channel harness, low-order points, REJECT, unsigned counters at 2^63−1 / 2^63 / 2^64−2 / 2^64−1, TX exhaustion, wiping |
| `PipeEngineSecureTest` | 42 | the handshake and first DATA through the engine against an independent fake P4, pacing, completion statuses, REFUSED / UNCERTAIN / blocked submissions, the 2 s deadline on both clocks, stale completions, every PipeEnd kind and the RESET rules, MTU 64 sizes, stages, retarget and VPN loss |
| `PipeEngineResetAndReadinessTest` | 5 | the teardown RESET never delaying the disconnect, readiness only after the last HELLO_ACK fragment |
| `PipeEngineTest`, `PipeEngineRoutesTest` | 31, 6 | TCP streams, credit, FIN/CLOSE, retirement, no replay, route rechecks, over the encrypted harness |
| `PipeSessionWireTest`, `PipeSessionStreamTest`, `PipeExhaustionTest` | 77, 57, 4 | the inner protocol at P (64/244/247/517), the fixture's inner HELLO/HELLO_ACK, Q12 stream IDs, bounds |
| `PipeConsoleTest` | 10 | the console endpoint on a session and through the engine: switches and LINK_STATE, records and reassembly, queuing within credit, CLOSE/CLOSE_ACK deadline, RESET 1, refusals 16/17/9, relay off, RESET 18, the 150 s watchdog |
| `PipeAttPolicyTest`, `PipeSecretTest`, `PipeConfigTest`, `PipeCooldownTest`, `PipeTargetTest` | 22, 28, 15, 9, 44 | ATT decisions, secret bytes (codes and passphrases, the fixture PSK), records and migration, cooldown, destinations |
| `PipeFixtureX1SessionsTest` | 10 | X1 v2 at MTU 64/244/247/517 replayed as the firmware's reference phone does: every phone value byte for byte (308 frames), send times, every console record, every CLOSE reason, the RESET 18 end |
| `PipeFixtureX2NegativeTest` | 7 | all 131 X2 vectors (firmware 1.0 regeneration, with the outer channel version byte): contract answers, version refusals that are never AUTH, synthetic refusals, UNSUPPORTED, must-understand and unknown-code answers, frames built byte for byte or never built, outer/GATT vectors against the channel and `PipeAttPolicy`, grouped as the reference phone's `test_x2.py` |
| `PipeSessionExtensionTest` | 19 | the 1.0 extension rules the vectors leave open: every must-understand bit, reserved bits, UNSUPPORTED (stream ids, fragments, flood, never answered), longer bodies, unknown codes and CLOSE reasons, the capability AND |
| `PipeFixtureX3PassphraseTest` | 39 | all 32 X3 texts: accept/reject, stored bytes and PSK identical to the P4's |
| `PipeFixtureX4RecordsTest` | 7 | all 73 X4 record vectors through the assembler (every split), the receiver and the builders; all 535 code vectors (canonical, display, reason, stored bytes, PSK) |
| `PipeLogRecordsTest` | 9 | stream and session records and the JSON line shapes of the qualification log |

`PipeGattServer`, `PipeRuntime` and `PhonePipeService` need Android and are covered only by review
and the hardware qualification above (stage 4 only). Tests use synthetic destinations only.
