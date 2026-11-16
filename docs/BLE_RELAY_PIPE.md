# Phone link (BLE relay pipe) — Android side (phone link v2: HW1-PIPE-v1 channel, inner protocol v2)

**Status: experimental. Phone link v2 was qualified on hardware on 2026-10-20, with the gaps below
(see [Qualification — phone link v2](#qualification--phone-link-v2-2026-10-20)); stage 4 (inner
protocol v1) was qualified on 2026-10-17 (see
[Qualification — phone link v1](#qualification--phone-link-v1-2026-10-17)).** A Pixel on GrapheneOS
and a HardwareOne P4 on a v2 image passed H1 (pairing with a device code, and the design-A fallback
on a passphrase link), H2 (console commands over the v2 console stream), H3 and R2 (relay switched
off mid-chat, chat over the phone, relay toggled beside the console, the console with relay off), H4
(`bledisconnect`, `bleconsole off`/`on`, swipe-away, idle logout), H6 (Bluetooth off/on, an app
kill) and H8 (`openble` to the direct path and back). H10 (version mismatch) counts from a
2026-10-19 P4-side run against a test peer, plus the fixtures. Not run yet: H5 (OTA over the console
stream), H7 (overnight soak), H9 (phone-client mode), H11 and H12. Every new link needs a fresh
console login, because there are no resume tickets yet. The link drops seen in that run came from
the radio or the P4, and the app recovered from each by itself. After the run, the fixed build was
checked on the phone: a Bluetooth off/on, and the new confirmation on STOP PHONE LINK (CANCEL keeps
the link running). Stage 4 had carried relay traffic in both P4 client modes, through the phone's
VPN. Timings quoted elsewhere on this page are design targets unless a Qualification section gives
a measurement.

The contract is the Android ↔ firmware decision record kept with the firmware project, with the
reasoning in its Android/firmware exchange notes. The IDs in brackets (R13, FW-5, PL5, …) are its
item IDs, which the code comments also cite. Phone link v2 is items PL1–PL15. Its wire is what
firmware-009 §5–§6 states, with that note's errata 1–8 (PL13), plus the precisions in firmware-010
§2. The firmware-generated fixtures X1 v2, X2 v2 and X4, and the v2 handshake golden, pin it byte
for byte. The frozen v1 fixtures still check the unchanged outer channel and the signal a v1 P4
gets, and X3 checks the passphrase rules. Where this page and the firmware working source disagree,
the firmware wins for interop and the difference is a bug to report.

## What it is

When a HardwareOne ESP32-P4 is away from usable Wi-Fi it can reach its existing HTTPS relay through
the phone, and the app console can run inside the same link:

```
relay:   P4 HTTP → P4 TLS → relay stream (slot 0–1) → HW1-PIPE-v1 over BLE → this app (GATT server) → TCP socket → VPN → relay
console: P4 CLI ⇄ console records (slot 2)          ⇄ HW1-PIPE-v1 over BLE ⇄ this app (GATT server) ⇄ app console (in memory, never a socket)
```

- **TLS is end to end between the P4 and the relay.** The app forwards opaque bytes. It never
  decrypts TLS, parses or rewrites HTTP, injects tokens, substitutes certificates, installs a CA or
  acts as a proxy. The P4 keeps the same URL, CA, certificate identity and token on both paths.
- **The BLE hop has its own encryption.** Every pipe frame travels inside HW1-PIPE-v1, an app-layer
  channel keyed by the phone link secret that both sides hold. That secret is either a device code
  the P4 generates (`phone pair new`) or a passphrase set with `phone secret`. There is no Bluetooth
  pairing, no bond and no address authority: proving the secret is the only admission. The secret
  authenticates the link, never a user, so the console still asks for `login` (PL4).
- For relay traffic the phone sees only the destination, byte counts and timing. Console records
  end in the app, as on any console connection; the pipe's own logs never carry their content.
- **The phone is the BLE peripheral**; the P4 is always the central. No hotspot, no tethering, no
  port forwarding, no VPN on the P4.
- Path selection (Wi-Fi first, one pre-HTTP fallback) is the P4's job. The app serves streams; it
  never picks routes, reconnects a failed socket or replays bytes.
- The phone link is separate from the direct console path (`openble`) and its Secure Channel v1: it
  shares no code, key or bond with it. When the link's secret is a code the P4 made (`phone pair
  new`) and `bleconsole` is on, the P4 offers its app console as a stream inside the link (slot 2),
  protected by HW1-PIPE alone. When it does not offer the stream (a passphrase link, or a code
  typed through `phone secret`), in glasses mode the console can still attach to the P4's command
  service on the link under Secure Channel v1. That fallback is called design A. See
  [App console over the pipe link](#app-console-over-the-pipe-link). (The pipe replaces the
  hotspot-based Home AI bridge, which terminated TLS on the phone and was removed in 2.7.1.)

In the app this is the **phone link**: one encrypted Bluetooth link between the P4 and the phone,
keyed by the secret alone. It carries up to three streams (two relay, one console), and relaying is
optional:

- **Phone link** (START / **STOP PHONE LINK**): the GATT server, advertising and the HW1-PIPE
  session. It needs only the secret; no destination is required. STOP PHONE LINK first asks *Stop
  the phone link?*, because it ends the console and relay forwarding alike (CANCEL keeps the link).
  A confirmed Stop ends the session with a best-effort stream-0 RESET 14 (CANCELLED).
- **Relay forwarding** (a switch on the page, plus an optional destination): the phone announces it
  to the P4 as the RELAY_ON flag. RELAY_ON is 1 while the switch is on, a destination is stored and
  the network is usable (a VPN covers this app and, on GrapheneOS, the Network permission is on).
  While relay forwarding is off, or no destination is stored, every relay OPEN is refused at once
  with OPEN_ERR 16 (SERVICE_OFF), ahead of the slot check; the P4 maps 16 to "Network" and may try
  Wi-Fi once. Switching it off mid-session first sends RELAY_ON 0 as a LINK_STATE, so the P4 stops
  choosing the phone path. The app then ends live relay streams with code 16 (OPEN_ERR while
  connecting, RESET once open). A request the P4 had already written then fails without a Wi-Fi
  retry (firmware-010 §3). The link, the session and the console stay up. Switching it on admits
  again.
- **Open console when the phone link is up** (on by default): see
  [App console over the pipe link](#app-console-over-the-pipe-link).
- **Keep the link in the background** (on by default): see [Lifecycle and recovery](#lifecycle-and-recovery).
- **Remove destination** deletes only the destination: RELAY_ON 0 goes out, then live relay streams
  end with code 4. **Forget this P4** deletes the secret and the destination and stops the link.

Code identifiers keep the "pipe" names (`PhonePipe`, `PipeEngine`, …); only the wording the user
sees says "phone link". The outer channel is still HW1-PIPE-v1, unchanged. The inner protocol is v2
(header byte 0 = `02`), and the app speaks v2 only (see [Inner protocol v2](#inner-protocol-v2)).

Code: `app/src/main/java/com/hardwareone/console/pipe/`, screen `ui/PhonePipeScreen.kt`; the console
side is in `ble/` (`BleManager`, `ConsoleCore`, `ConsoleTransport`, `LegacyGattTransport`,
`PhoneLinkTransport`).

| Responsibility | Owner |
| --- | --- |
| Pure bounded protocol/stream state, inner v2: three slots by class, flags and LINK_STATE, credit (no Android, no sockets, no clocks) | `PipeSession`, `PipeWire`, `PipeTarget` |
| HW1-PIPE-v1 initiator: handshake, DATA sealing, unsigned counters | `PipeSecureChannel` |
| Passphrase entry rules, device-code parsing and check symbol, PSK derivation | `PipeSecret` |
| One session at a time, one notification outstanding, completion deadline, teardown, per-stream sockets, generations, the phone's flag byte | `PipeEngine` |
| Type 4 to the console endpoint, types 1–3 to the relay connector, never crossed | `DispatchingConnector` |
| The phone's end of the console stream (in memory, never a socket) | `ConsoleEndpoint` |
| Console record codec: INFO, TEXT, BLOB, CARD, MIRROR and ABORT in; COMMAND and BINARY out | `ConsoleRecords`, `ConsoleReceiver` |
| VPN-bound DNS + single TCP connect | `VpnPipeConnector` (`PipeNetwork.kt`) |
| GATT server instances, CCCD admission, advertising, instance retirement | `PipeGattServer` |
| Bluetooth OFF → ON: keep or drop the open server, so exactly one opens | `AdapterCycle` |
| ATT request decision table | `PipeAttPolicy` |
| Global 30 s authentication cooldown | `PipeCooldown` |
| Version-mismatch streak and 3-strike latch | `PipeVersionLatch` |
| The console's per-session view of the link (an older session never replaces a newer one) | `LinkGate` (`PipeLinkGate.kt`) |
| Secret (and whether it is a device code), destination, relay switch and background setting storage | `PipeStore`, `PipeConfig` |
| Foreground service, boot/update receiver, runtime (PSK, VPN tracking, adapter receiver, wake lock) | `PhonePipeService`, `PipeBootReceiver`, `PipeRuntime` |
| Process-wide state, intents, status wording, session tokens, the app's half of CONSOLE_WANTED | `PhonePipe` |
| Which transport holds the console (one at a time); when CONSOLE_WANTED is up | `BleManager` |
| Transport-neutral console: reply lines, cards, captures, login notices, silent-device watchdog, design A's one resend | `ConsoleCore`, `ConsoleNotices`, `ConsoleResend` |
| Console over GATT: direct (`openble`) and design A, with Secure Channel v1 | `LegacyGattTransport` |
| Console over the v2 console stream | `PhoneLinkTransport` |

Threads: Bluetooth callbacks only copy their value and queue an event. One engine thread processes
events in order, submits notifications and runs timers, and never holds the engine lock across the
notify binder call. A separate watchdog thread enforces the notification deadline. Broadcasts, VPN
changes and session ends hop onto one runtime thread. Each relay stream has its own connect, reader
and writer threads, which block only on their own socket. The console stream has no threads of its
own. The engine thread decodes its DATA inline, and its records go straight into the session's
buffer, so a send never waits on Bluetooth and the receive path never waits on a send. Its events
reach the console once the engine lock is released.

## Prerequisites

**Phone**

- Android 8.0+ (API 26) with BLE peripheral support (`isMultipleAdvertisementSupported()`); the
  page says so if advertising is impossible. Qualification uses a Pixel on GrapheneOS 2026061800
  or later (earlier builds can hold every notification completion forever after a congested
  disconnect).
- The app built from this repository, installed as an ordinary APK. No Google services.
- Permissions: **Nearby devices** (`BLUETOOTH_CONNECT` + `BLUETOOTH_ADVERTISE`, Android 12+) is
  required. Notifications (Android 13+) are optional but make the service and the tap-to-resume
  fallback visible. On GrapheneOS the per-app **Network** toggle must be on for relay forwarding:
  without it every relay connection is refused (RELAY_ON stays 0), while the link and the console
  still work.
- **For relay forwarding only** (the link and the console need no VPN): **WireGuard** (or any VPN
  app — Android does not let an app tell which) with a tunnel whose AllowedIPs route the relay
  address, and **this app not excluded** from it. If the P4's URL uses a DNS name, the tunnel needs
  a DNS server (`DNS =` in WireGuard) that its own AllowedIPs route; otherwise every DNS-name OPEN
  is refused with code 5 rather than resolved outside the tunnel. An IP-literal URL needs no DNS.
- For relay, *Always-on VPN* is recommended so the tunnel comes back by itself. *Block connections
  without VPN* (lockdown) is optional: the pipe fails closed on its own (VPN-bound DNS and sockets,
  route checks, stream teardown on loss).
- One-time recovery setup (see "Lifecycle and recovery"): battery **Unrestricted**, GrapheneOS
  Bluetooth timeout left **off** (the default).

**P4 firmware**: a phone link v2 build (firmware-009: `ENABLE_BLE_PHONE_PIPE`, inner protocol v2,
the console stream and `phone pair new`). The app speaks inner version 2 only, so firmware older
than v2 is not supported and needs a flash. The inner HELLO of such firmware gets the version
signal, and after three such sessions in a row the app stops advertising and the page offers
**RETRY** (see [Inner protocol v2](#inner-protocol-v2)). In the other direction, a 2.7.x app cannot
use v2 firmware: the P4 latches "phone app too old" after three strikes. Direct mode (`openble`)
works with either. Update the P4 and the app together. Firmware items F1, F2, F3, F5, A-1, A-3,
A-4, A-5 are in the firmware source (its `docs/PHONE_PIPE_HANDOFF.md`), with fixtures X1–X3 (v1)
and X1 v2, X2 v2 and X4 (v2). Its `docs/PHONE_CONSOLE_VS_PIPE.md` still describes design A only;
the phone link status block is its `docs/APP_JSON_CONTRACT.md` §11.9.

## Setup

Nothing is learned from traffic. The phone serves exactly one relay destination and refuses a relay
OPEN for anything else before DNS or TCP. The console's OPEN is not a destination and never reaches
DNS or TCP.

1. **On the P4**, locally (on the OLED or the serial console; never over Bluetooth), pick the mode,
   then pair:
   - `blemode client` (alias `glasses`): the glasses, the ring and the phone link. The pipe starts
     with the glasses client (at boot or with `openg2`) whenever a phone secret is set; with the
     glasses client running, `phone start` starts a stopped pipe beside it.
   - `blemode phone-client` (alias `phonelink`), then `phone start`: the phone link only. (`phone
     start` with the glasses client stopped also selects this mode.) With a device code the P4
     offers its console in this mode too (firmware-009 §2.4); this app has not been run against
     that mode yet (H9).

   **Pair with a device code** (recommended: the link then carries the console as well as relay).
   As a super admin, on the OLED choose Bluetooth → Phone → **New code and pair**, or run `phone
   pair new` on the serial console. The P4 makes a 16-symbol code with a check symbol and stores it
   as the phone secret. It shows the code once (`XXXX-XXXX-XXXX-XXXX`, on the OLED screen or in one
   serial line, never in logs, command results or the console mirror), restarts the link and keeps
   trying to pair for 3 minutes.

   **Or set a passphrase** (no console stream): `phone secret <passphrase>` as a super admin on the
   serial console. A link keyed by a passphrase, or by a code typed through `phone secret`, carries no
   console stream, because the P4 offers its console stream only with a code it made itself. In glasses mode
   the console can then attach by design A, which also needs `blesecret` (see
   [App console over the pipe link](#app-console-over-the-pipe-link)).

   These commands are the firmware's; its docs are authoritative. In glasses mode the glasses and
   ring setups go first on the P4's one setup worker, so the phone may wait its turn.
2. **On the phone**: ⚙ Settings → **Phone link** → *Phone link setup*. With no secret stored both
   forms show; with one stored, tap **PAIR WITH A DEVICE CODE** or **CHANGE PASSPHRASE**.
   - **Pair with a device code**: type the code the P4 shows (the field is masked; SHOW reveals
     it). Case, dashes and spaces do not matter, and I, L and O read as 1, 1 and 0. The field checks
     the code's check symbol as you type: it says *A valid device code.*, or, once 16 characters are
     in, *Not a valid device code. Check each character against HardwareOne's screen.* **PAIR** stays
     disabled until the code passes. The app stores the 16 canonical symbols. Pairing ends any
     current session.
   - Or, for a passphrase link, enter the same passphrase. The field checks the rules below as you
     type and shows the byte count.
   - Neither secret ever leaves the phone. This is all the link needs.
   - For relay forwarding (optional, and it can wait): enter the P4's AI base URL exactly as
     configured there, for example `https://relay.example.com:8443/v1`, tap **Approve
     destination**, and turn **Relay forwarding** on. The page shows what will
     be approved (`relay.example.com:8443`, DNS name). IP literals such as `https://192.0.2.10/v1`
     or `https://[2001:db8::10]:8443/v1` work too. Forms the firmware would read differently are
     refused with a reason: shorthand/octal/hex IPv4, IPv6 zone IDs, embedded dotted IPv4 or
     IPv4-mapped IPv6, trailing dots, empty or over-long labels, U-labels (use the `xn--` form),
     ports outside 1–65535.
   - Tap **Start** and grant Nearby devices (and notifications) if asked. The status reads
     *Waiting for HardwareOne*.
3. **On the P4**: with a device code nothing more is needed while its 3-minute window runs (if it
   has lapsed, run `phone pair` to open a 60 s window). With a passphrase, run `phone pair` (serial
   or OLED admin) while the phone is advertising; it opens a 60 s pairing window. Then `phone
   status` reads `pipe=ready … paired=yes auto=on`. The phone goes *Authenticating* → *Secure
   channel up* → *Ready (phone side)*, and *Ready* once the P4 sends its first OPEN (relay or
   console). Both Ready states are followed by the relay state (*relay off*, *relay on*, *relay on · no
   destination*, *relay on · network unavailable*, or *1 stream* / *N streams*).
   The page's *Console stream* row says whether the P4 offers the console. A verified pairing also
   turns on the P4's automatic reconnect, so it reconnects by itself after the link drops.

   Pairing here is the shared secret (device code or passphrase) and its PSK channel, not an
   Android bond. If an earlier build left a bond for HardwareOne in Android's Bluetooth settings and
   the pipe or the console link fails, **Forget** it there. Neither the pipe nor the console uses a
   bond, and neither the page's FORGET THIS P4 nor `phone forget` on the P4 removes an Android bond.

The P4 finds the phone by a short passive scan for the service UUID, and Android cannot advertise
faster than about every 100 ms, so an attempt can report `phone not found`; just retry.

The service keeps running (notification "Phone link", with a **Stop** action) until it is stopped
from the page or the notification. The page's STOP PHONE LINK asks first; the notification's Stop
does not. With *Keep the link in the background* off, it also stops 5 minutes after you leave the
app. That stop ends the session with a stream-0 RESET 18 (PAUSED), which the P4 does not count as a
version strike. It is a `connectedDevice` foreground service so that it keeps running with the
screen locked.

## App console over the pipe link

The app console reaches the P4 over the phone link in one of two ways. The P4's CONSOLE_OFFERED
flag decides which, per link: it comes in the inner HELLO, then in LINK_STATE.

| | Console stream (v2) | Design A (fallback) |
| --- | --- | --- |
| When | The P4 offers it: its phone secret is a code it made (`phone pair new`) and `bleconsole` is on (the default) | The P4 does not offer the stream: a passphrase link, or a code typed through `phone secret`, in glasses mode (`blemode client`) |
| What | Stream slot 2 inside the HW1-PIPE session; no GATT client, no extra secret | A GATT client of the P4's command service (`12345678-…def0`) on the same link, under Secure Channel v1 |
| On the P4 | `bleconsole on` | `blesecret <passphrase>` and `bleconsole on` |
| In the app | the device code as the link secret | the same console passphrase under ⚙ → Secure channel |
| Relay forwarding | not needed: on or off | not needed: on or off |

The app prefers the stream whenever the P4 offers it, and runs one console at a time. Either path
shows on the Devices page as **HardwareOne (via phone link)**. On a passphrase link in `blemode
phone-client` there is no console on the link. `openble` switches the P4 to server mode for the
direct scan-and-connect path (MTU 517), which is unchanged. `bleconsole status` shows the console's
state on the P4, `bleconsole off` ends its session at once, and `phone status` shows it as
`console=` (for example `waiting-phone`, `no-secret`, `off` or `signed-in`).

**Console stream rules on the phone:**

- **CONSOLE_WANTED.** The phone announces this flag (bit 1) while all of these hold:
  - the stored secret is a device code;
  - the pipe session is ready;
  - either *Open console when the phone link is up* (Phone link page, on by default) is on and no
    direct console ran during this link's session, or you tapped **HardwareOne (via phone link)** on
    it;
  - no GATT console (direct or design A) is up or starting;
  - the app's console is running: the app has been opened since its process started and was not
    swiped away (after a background restart the console waits until you open the app);
  - you have not detached on this session;
  - the app is visible, or was hidden for at most 30 minutes, or carried command results (a COMMAND
    or BINARY out, TEXT or BLOB in) within the last 30 minutes.

  When the flag falls on its own, the P4 closes an open stream with CLOSE 4. Swiping the app away
  drops it at once, and the phone then closes the stream itself (CLOSE 0).
- **Opening.** The P4 opens the stream when the session is ready, it offers the console,
  CONSOLE_WANTED is 1 and slot 2 is free. The OPEN is type 4 (LOCAL), port 1, address length 0,
  limit 4096. The phone checks it in firmware-009 §6.2 #4's order: a nonzero length is a protocol
  error; a port other than 1 gets OPEN_ERR 17; not wanted gets 16, followed by a LINK_STATE with the
  phone's flags; a second console gets 9. Otherwise the answer is OPEN_OK with limit 4096. Type 4
  never becomes a destination or a socket.
- **Ready.** The P4's first record, INFO, makes the console Ready. The Devices card shows the
  board's model as its Name, its firmware version, the link's MTU, *Secure yes* and *Link via phone
  link*. The console says *Console open over the phone link. Log in with: login <username>
  <password>*. The stream starts signed out, and auto-login runs if it is on.
- **Open and INFO timeouts.** If no OPEN comes within 15 s of the console expecting one, the console
  reports *Console did not open on the phone link* (an error line and the Console page's status
  line) and says to check `bleconsole status` on HardwareOne, then tap **HardwareOne (via phone link)** again. A stream whose INFO does
  not arrive within 20 s is closed (*The console stream did not start; HardwareOne opens it
  again.*), and the P4 opens a fresh one.
- **Records** (their byte layout and limits are under [Streams](#streams)), split across DATA
  frames wherever they fall. From the P4:
  - INFO: first, and only once.
  - TEXT: one reply message per MORE chain, at most 4608 bytes.
  - BLOB: one `fileread … bin` window.
  - CARD: a notification card's JSON, without the `#NOTIF ` prefix.
  - MIRROR: `outble` mirror and `blesend` lines, shown but never read as a reply, a capture or a
    login.
  - ABORT: a reply cut after a P4-side stall; the console says *Output not confirmed: HardwareOne
    stopped sending that reply part-way.*

  From the phone: COMMAND (one CLI line) and BINARY (one OTA frame). Unknown types and the reserved
  TICKET are skipped. A malformed record gets stream RESET 1, and the P4 reopens after 2, 5 and
  10 s.
- **Sizes and flow.** A command is at most INFO's `line` (511 bytes). A longer one fails at once
  (*Command too long for the phone link console …*) and is never sent; line breaks go as spaces. The
  phone reads console DATA as it arrives and grants credit as consumed + 4096, so its receive path
  never waits on its own sends. The P4 holds back credit while it is busy. A command that does not
  fit then is refused with *HardwareOne is still taking in earlier commands, so this one was not
  sent. Try again in a moment.* An OTA sends at most 8 BINARY records (at most 489 bytes each)
  between `otawrite status` checkpoints. A frame refused for want of credit waits once for the P4's
  next CREDIT; otherwise the batch ends early and the checkpoint says where to resume. That has not
  been run on hardware yet (H5).
- **Independent of relay.** Relay off, a destination change, a VPN loss or a route change never
  touch the console stream.
- **Ends.** The CLOSE carries the reason. The link and relay stay up through every CLOSE:

  | CLOSE | From | Cause | The console says | Next stream |
  | --- | --- | --- | --- | --- |
  | 0 | phone | DETACH CONSOLE or swipe-away (CONSOLE_WANTED 0 goes out first, as a LINK_STATE), or a missing INFO | *Console detached. The phone link stays up.* (detach) | when CONSOLE_WANTED rises again (after a detach: a tap on **HardwareOne (via phone link)**, or the next session); after a missing INFO, in 2, 5 or 10 s |
  | 1 | P4 | a malformed record, or the P4 could not bind its console session | *Console error; reconnecting* | after 2, 5 and 10 s |
  | 2 | P4 | `bledisconnect`, the OLED's *End console*, or the P4 lost the console session | *Session renewed; log in again* | at once, signed out |
  | 3 | P4 | `bleconsole off` (with a LINK_STATE carrying CONSOLE_OFFERED 0) | *Console turned off on the device* | after `bleconsole on` |
  | 4 | P4 | CONSOLE_WANTED fell | nothing | when it rises again |
  | 5 | P4 | the signed-in user was revoked | *Signed out by the device* | at once, signed out |

  A RESET of the stream, a link loss or the session's end shows *Console closed: its stream on the
  phone link ended.* After the phone's RESET 1 the P4 reopens in 2, 5 or 10 s; after a link loss, on
  the next ready session. The stream's id is the console session's identity, so this path has no
  de03 probe and no renewal resend.
- **Login.** The stream always needs `login`, even with `blerequireauth` off. Every new link
  (Bluetooth off/on, an app kill, the return from `openble`) starts signed out, because there are no
  resume tickets yet. After the P4's idle logout (`[ble] Session expired …`, 15 minutes by default)
  the stream stays open, signed out, and the app offers to log in again. Auto-login does not run
  after an expiry.

**Design A rules on the phone** (only when the P4 does not offer the stream). The P4 is the central
for the pipe and, on the same connection, the GATT server for the console; the app joins that link
instead of scanning.

- **Secure channel required.** Without the passphrase in the app the console does not attach. The P4
  refuses plaintext and, without `blesecret`, does not answer the handshake at all.
- **Attach on ready.** When the pipe reaches *Ready (phone side)* without a console stream on offer,
  the app has a usable Secure Channel passphrase, the console is idle, the user has not detached
  during this pipe session and *Open console when the phone link is up* is on, the app waits about
  500 ms, checks that the same pipe session is still ready, and connects a GATT client to the exact
  device the pipe admitted: no scan, no address lookup, no connection-priority or PHY request. Then
  service discovery, `requestMtu(517)` (the P4 answers 244; the app never asks for less, which would
  shrink the pipe's MTU), the RESPONSE subscription, the secure channel and the usual login. Each step has about 3 s, except service discovery, which has
  12 s (with no cached GATT table, Android walks the P4's whole table at its idle connection
  parameters, which took longer than 3 s on hardware). A missing MTU answer falls back to the
  pipe's MTU, and an unanswered HELLO is sent once more, byte for byte. If the P4 was only slow and
  answers both HELLOs, the CONFIRM already sent no longer matches its keys: the app ignores the P4's
  `AUTH_FAILED` REJECT for that CONFIRM (it is no passphrase verdict) and runs one fresh handshake on
  the same client, with no HELLO resend. Tapping **HardwareOne (via phone link)** attaches by hand
  while the pipe is ready.
- **Automatic attaches stay quiet.** A failed attach on the ready edge writes its reason to the console
  and the pipe page's *Console* row (for example *Not attached: no console on the phone link*) but
  shows no dialog; a manual attach shows one. When the link has no command service (`blemode
  phone-client` on a passphrase link), auto-attach leaves that pipe session alone; a mode change on
  the P4 always drops the link, so the next session tries again. When the app has no usable
  passphrase, auto-attach stops trying until a manual attach, the *Open console when the phone link
  is up* switch or a passphrase change. A handshake that gets no answer is followed by a read of
  `…de03`: `{"state":"unavailable"}` means the console is off on the P4 (`bleconsole off`, or no
  `blesecret`), which the app treats as a setting, not an error: it closes its client and leaves that pipe session alone (a manual attach still says so in
  the dialog). The *Console* row shows a reason only for the pipe session it was found on.
- **Sizes.** At MTU 244 a command is at most 216 bytes (MTU − 3 − 25); a longer one fails at once with
  an error and is never sent.
- **No reconnect.** A lost console link is closed, not retried, and the idle auto-disconnect does not
  apply; the console waits for the pipe's next ready. While the pipe has no link after a session over
  it, RECONNECT hides and the Devices page says to start the pipe or tap SCAN.
- **Detach before the pipe releases the link.** Whenever the pipe's session leaves ready (Stop, Forget,
  a secret change such as pairing with a device code or a new passphrase, a session end, Bluetooth
  off), the app closes the console's client first, synchronously, and only then lets the pipe drop
  or retire the link. The console never holds the link up, and the pipe never changes its GATT
  database for it.
- **User detach logs out.** **DETACH CONSOLE** (Devices page) sends an encrypted `logout` (waiting
  at most about 1 s), then closes only the console's client; the pipe keeps the link, and the
  console stays detached until the pipe leaves ready and comes back. Without the logout the P4's
  session would stay signed in while the pipe stays ready, and a later handshake on that link would
  inherit the login. Closing the app's screen (swiping it from recents while the pipe's service
  keeps running) logs out the same way before the client closes.
- **Ends on the P4.** `bledisconnect` (also the OLED's *End console*), `bleconsole off` and a
  `blesecret` change end only the console session; the pipe keeps the link. The P4 sends the app
  nothing when that happens (the `bledisconnect` reply goes to whoever ran it), so the app finds out
  from its next command:
  - After `bledisconnect`, `bleconsole off` then `on`, or `blesecret` cleared and set again, the
    first DATA frame the new session sees gets one plaintext SC_REJECT `0x03` ("no channel"); the P4
    sends it once per session and runs neither that frame nor any after it. The app then runs the
    Secure Channel handshake again on the same client and asks for the login again (auto-login runs
    if it is on). A changed `blesecret` then fails the handshake with the usual wrong-passphrase
    message.
  - **What the console says about the last command.** Frames sent before the renewal reached the old
    session, which may have run them and dropped the result. So a command is known not to have run
    only when nothing went out after it (no page poll, capture or OTA chunk). The app resends it
    once, by itself, only when also: you typed it in the console (page actions have their own
    timeouts and refreshes), it was the only command since the last reply, it carries no
    credentials (`login`, `wifiadd`, `otapin`, `useradd`, `userchangepassword`, `espnowremote`,
    `phone secret` and the rest of the firmware's redaction list, also behind `remote:` or `@`) and
    does not end the session again (`logout`, `bledisconnect`, `bleconsole`, `blesecret`), the same
    account logs in again, and that happens within 2 minutes of sending it. The console says which
    case applies:
    - *"…did not run… it is sent again once the same account has logged in"*: do not run it
      yourself; after the login the console says *"Sending the command that did not run again."*
      If a different account logs in, the 2 minutes pass, or you type another command first, the
      console says it was not sent again.
    - *"…did not run… then send it again if you still need it"*: nothing is kept; run it again
      after logging in if you still want it.
    - *"…the last command may not have run…"*: it may have run on the old session; check (for
      example list the files or photos) before running it again.
    - *"HardwareOne renewed the console session."* with no word about a command: none of yours
      was waiting (a page's request drew the REJECT, and the page asks again).
  - After `bleconsole off` alone, the P4 drops the link's writes and sends no signal. When a command
    goes unanswered (or a page's request times out with nothing received), the app reads `…de03`;
    `{"state":"unavailable"}` means the console is off there, and the app closes its client as at
    attach time (*Console* row: *Not attached: console off on HardwareOne*) and leaves that pipe
    session alone, so after `bleconsole on` tap **HardwareOne (via phone link)** to attach again. Any
    other answer means the P4 is only busy, and the silent-device warning says so (no passphrase
    hint on this link: the handshake proved it).

**Both paths:**

- **One console at a time; a direct connect never shares the pipe's link.** A direct connect, or an
  auto-reconnect retry, still pending when the pipe reaches ready on the same P4 is closed (close
  only). The console moves to the phone link: the stream when the P4 offers it, else the attach. A
  direct connect to another board (picked after SCAN) drops CONSOLE_WANTED first, and the P4 then
  closes the stream (CLOSE 4). RECONNECT, the OTA return and the widget go back the way the last
  session went, so a board updated over a direct link is never swapped for the pipe's board. A
  direct console to another board during a pipe session also keeps the automatic open off for the
  rest of that session (tap **HardwareOne (via phone link)** to open it). A direct connect,
  RECONNECT or retry that finds the pipe's own device goes onto its link the way a tap on that entry
  does.
- **Login notices.** `[ble] Authentication failed.` does not change the login state (the P4 keeps any
  login it had); `[ble] Login locked out. Retry in N seconds.` skips auto-login for N s, with no
  automatic retry afterwards; `[ble] Session expired for user '…'` offers to log in again.
- **Ends with the pipe.** `closeble` in glasses mode stops the pipe and the console with it, and so
  does anything that stops the pipe or changes the BLE role (`phone stop`, `phone secret`, `phone
  pair new`, `blemode server` or `phone-client`, `openble`).
- **Privacy.** No P4 address is shown, logged or stored for this path. On the stream, INFO names the
  board and its firmware. Design A's link has no Device Information service, so no firmware version
  comes from it.

The pipe page shows the console's state in its *Console* row: *Attached*, *Attaching…*, *Not
attached* (with the reason when one is known, as *Not attached: …*), *Waiting for the phone link* or
*Off*. Its *Console stream* row shows whether the P4 offers the stream: *offered by HardwareOne*, or
*not offered (needs a device code and bleconsole on)*.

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
  scan response, no endpoint. It runs while the server is open, the secret's PSK is derived (no
  destination is needed), the version-mismatch latch is not set, nobody is admitted, no instance is
  being retired and no cooldown runs. It is never gated on Wi-Fi, the VPN, relay forwarding or the
  console.
- The console stream adds no attribute: it travels in the same RX and TX values as the relay
  streams.
- The service is never added or removed while a session is up.

ATT requests (`PipeAttPolicy`):

| Request | Answer | Effect |
| --- | --- | --- |
| RX write command from the admitted peer | none | delivered to its session |
| RX write command from anyone else | none | dropped |
| RX write request (prepared or not) | 0x06 (0x07 for a nonzero offset) | ends the session if from the admitted peer |
| Write request to any other characteristic | 0x06 | none |
| First valid CCCD `01 00` | 0x00 | admission (below) |
| CCCD `01 00` from a second device, during the cooldown or an instance retirement, before the PSK is ready, or while the version-mismatch latch is set | 0x11 | none |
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
(this app's direct or design-A console client) and other apps' links. A connection is therefore
never a candidate.

1. **Admit** on the first valid CCCD `01 00` write request when the negotiated MTU is at least 64,
   no cooldown runs, the PSK is ready, the version-mismatch latch is not set and nobody is admitted.
   The secure channel and HELLO are prepared before the answer; the app then answers 0x00, stops
   advertising and calls `server.connect(device, false)` for that device only, so that
   `cancelConnection` can later drop it. HELLO is submitted right after. A failed link-holder `connect` ends the session as a
   transport failure.
2. **Refuse** any other device's CCCD, and any CCCD during the cooldown, with 0x11. MTU < 64 gets
   0x0d. A duplicate, malformed or disabling CCCD from the admitted peer ends that session.
3. **Unrelated links** are never held, cancelled or disconnected.
4. **Resume advertising** after the session's teardown, or when the cooldown ends.

Every admission gets a fresh session token from one process-wide counter, so tokens keep increasing
across Stop/Start; the console's view of the link relies on that ordering. Callbacks are forwarded
only when they come from the admitted device on the admitted server instance, and the engine drops
any event whose token is not the current session's (shown as "Stale callbacks dropped").

## HW1-PIPE-v1 handshake

The phone initiates, right after its CCCD answer. `PipeSecureChannel` is a new class, wire-identical
to the firmware responder; it does not reuse the console `SecureChannel`. Phone link v2 leaves this
outer channel unchanged: the same messages, labels and key schedule (the v2 handshake golden's
handshake and key fields equal the v1 golden's).

| Message | Direction | Bytes | Layout |
| --- | --- | --- | --- |
| HELLO | phone → P4 | 49 | `01 ‖ phonePub(32) ‖ phoneNonce(16)` |
| HELLO_ACK | P4 → phone | 49 | `02 ‖ devicePub(32) ‖ deviceNonce(16)` |
| CONFIRM | phone → P4 | 19 | `03 ‖ AEAD(kP2D, nonce(0, 0), "ok")` (2 + 16 tag) |
| CONFIRM_ACK | P4 → phone | 19 | `04 ‖ AEAD(kD2P, nonce(1, 0), "ok")` |
| REJECT | P4 → phone | 2 | `05 ‖ reason` (handshake only) |
| DATA | both | 25 + n | `10 ‖ counter(u64 BE) ‖ ciphertext(n) ‖ tag(16)` |

Key schedule:

- **PSK** = PBKDF2-HMAC-SHA256(secret bytes, salt = ASCII `HW1-PIPE-v1` (11 bytes, no NUL),
  100 000 iterations, 32 bytes). For a device code the secret bytes are its 16 canonical ASCII
  symbols (no dashes); for a passphrase, its normalised bytes. Derived on the runtime thread when the
  secret loads, before advertising, never in a Bluetooth callback.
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
first DATA is counter 1 carrying the inner HELLO (sequence 0, header byte `02`); the phone answers
with counter 1 carrying HELLO_ACK sequence 0. Nothing else is sent before that, with one exception:
a HELLO under another inner version gets the version signal as the phone's first and only inner
frame (see [Inner protocol v2](#inner-protocol-v2)). Each inner frame (12-byte little-endian header
plus body) travels as exactly one DATA value.

**Deadlines.** Android's 4.5 s runs from its CCCD answer to CONFIRM_ACK, inside the P4's 5 s from
CCCD submission. The inner-HELLO 3 s starts when CONFIRM_ACK verifies; time spent in our own CCCD
answer and link-holder call counts as a local stall, never as the peer's fault. Once the session is
ready, 150 s with nothing received ends it (DEADLINE). The P4 sends a link PING after 60 s without
RX or TX, so a healthy link never trips this rule; it bounds a stale ready state after the P4's side
of the link is gone. A short wake lock is taken synchronously before the CCCD answer and the moment
a relay stream's OPEN is admitted; console traffic takes the same short lock at most once every
5 s. A partial wake lock then covers the handshake, any teardown and live relay streams; the console
stream never holds it. The engine's deadlines and the cooldown run on `elapsedRealtime`, so they
keep counting while the phone is locked.

**Failures.** A crypto or outer-channel failure ends the session silently: no frame is sent, and the
channel wipes its keys. Nothing is ever sent in plaintext after the handshake. Each session's
ephemeral key, shared secret, session keys and counters are wiped at its end. The PSK stays cached
in memory while the pipe is configured and running, and is wiped on a secret change, Forget, Stop
and service shutdown. On the JVM this zeroing is best effort.

## Inner protocol v2

The inner protocol follows firmware-009 §5.1 (PL1–PL3). Every inner frame has a 12-byte
little-endian header, then the body: `version u8 (02) ‖ op u8 ‖ stream u16 ‖ sequence u32 ‖
length u16 ‖ flags u8 (FIRST 01, LAST 02; none on DATA) ‖ 00`. The layout is v1's; only the version
byte changed. Each direction's sequence starts at 0 and is contiguous. Control messages travel FIRST … LAST and are
reassembled in one 272-byte buffer per direction, within 2 s.

| Message | Op | Stream | Body |
| --- | --- | --- | --- |
| HELLO (P4) | `01` | 0 | `nonce(8) ‖ 03 ‖ p4Flags ‖ offer u16` (12 B; offer 20–512) |
| HELLO_ACK (phone) | `02` | 0 | `echo(8) ‖ phoneNonce(8) ‖ 03 ‖ phoneFlags ‖ chosen u16` (20 B) |
| OPEN / OPEN_OK / OPEN_ERR | `10` / `11` / `12` | id | `limit u32 ‖ port u16 ‖ type u8 ‖ len u8 ‖ address` / `limit u32` / `error u16` |
| DATA | `20` | id | bytes |
| CREDIT / FIN | `21` / `22` | id | `u32` |
| CLOSE / CLOSE_ACK / RESET | `23` / `24` / `25` | id (RESET also 0) | `reason u16` / empty / `error u16` |
| PING / PONG | `30` / `31` | 0 | `cookie(4)` |
| LINK_STATE | `32` | 0 | `u32`: the sender's flag byte in bits 0–7, the rest 0 |

The `03` in HELLO and HELLO_ACK is max_streams: two relay slots and the console (see
[Streams](#streams) for slots, admission, credit and ends).

- **Flags.** The P4's byte (in HELLO, then LINK_STATE) has bit 0 CONSOLE_OFFERED. The phone's byte
  (in HELLO_ACK, then LINK_STATE) has bit 0 RELAY_ON (relay forwarding on, a destination stored, a
  VPN covering the app and the Network permission on) and bit 1 CONSOLE_WANTED (the stored secret is
  a device code and the app wants the console; see
  [App console over the pipe link](#app-console-over-the-pipe-link)). Any other bit is BAD_PROTOCOL.
- **LINK_STATE** (`0x32`) is stream 0, FIRST|LAST, sent only while ready, and is a full snapshot.
  HELLO_ACK is the phone's first announcement, so its first LINK_STATE follows only a later change.
  Rules for the phone's LINK_STATE:
  - It goes out when the phone's flags change, at most one per second counted from queue time, and
    an unsent one is overwritten.
  - After refusing a stream with 16 or closing the console, the phone sends one even if nothing
    changed (still spaced 1 s).
  - When the phone itself ends streams because a flag fell, that LINK_STATE goes out at once,
    whatever the spacing, ahead of them: RELAY_ON 0 before the relay RESETs (relay off, destination
    removed; a destination change keeps RELAY_ON 1 and resets the relay streams with 4), CONSOLE_WANTED 0 before the phone's console CLOSE (firmware-010 §2). On a
    VPN loss the relay streams are reset first and RELAY_ON 0 follows (see [VPN loss](#vpn-loss)).
  - The phone enforces no rate on the P4's LINK_STATE.
- **Errors** 1–18 are known in OPEN_ERR, stream RESET and stream-0 RESET alike; 19 and above is a
  protocol error. New in v2: 16 SERVICE_OFF, 17 UNSUPPORTED and 18 PAUSED (when each is sent: the
  table under [Streams](#streams)).
- **Version signal** (firmware-009 §5.4). When the P4's inner HELLO, or any frame it sends before
  ready, carries another inner version, the phone's first and only inner frame is exactly
  `01 25 0000 00000000 0200 03 00 | 0200`: a stream-0 RESET 2 under a v1 header byte, which a v1 P4
  can read. Three such ends in a row latch the app: it stops advertising until **RETRY** (see
  [Session ends, cooldown and RESET](#session-ends-cooldown-and-reset)).

Examples (firmware-009 §5.1): a P4 HELLO at MTU 247 offering the console,
`02 01 0000 00000000 0c00 03 00 | <nonce8> 03 01 db00`; a phone LINK_STATE with CONSOLE_WANTED only,
`02 32 0000 <seq> 0400 03 00 | 02000000`; the console's OPEN body, `00100000 0100 04 00`.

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

The inner HELLO must offer 20–512, say exactly three streams and carry a P4 flag byte with only bit
0 defined. HELLO_ACK echoes the P4's nonce, carries a nonzero phone nonce, says 3 streams, carries
the phone's flag byte, and chooses `min(P, offer)` (at least 20). Everything from HELLO_ACK on is
framed at that size. A console record is split across as many DATA frames as it needs: at MTU 244
(inner DATA body 204) a 511-byte COMMAND, 515 bytes with its record header, takes three.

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
- **Receipt** shows only in the P4's authenticated responses: its inner sequence, OPEN, CREDIT,
  CLOSE_ACK and PONG, and on the console its records (INFO after OPEN_OK, the TEXT that answers a
  COMMAND). Even those do not prove delivery or execution at the relay, and TCP acceptance is not
  execution.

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

**Bluetooth restart** (`AdapterCycle`). Turning Bluetooth off closes the server and ends the session
as Transport. When Bluetooth comes back on, exactly one server opens:

- After an OFF the app saw, a server that the 1 s tick already opened as the adapter came up is
  kept, since closing it would drop a P4 connect in flight.
- A server that outlived a stack restart whose OFF never arrived is dropped and opened again
  (otherwise it would never advertise).

Before any link is released, a server closed or an instance retired, the app console lets go of the
link: a design-A client is closed first, and the link published for the console is cleared.

A failed `openGattServer`, `addService` or advertising start is retried with backoff (2 s, 5 s,
15 s, then every 30 s), checked once a second.

## Session ends, cooldown and RESET

Every session end has one kind, which decides the cooldown and whether an encrypted RESET is
allowed:

| Kind | Causes | 30 s cooldown | Encrypted RESET |
| --- | --- | --- | --- |
| Authentication | Malformed, wrong-size or out-of-phase HELLO_ACK or CONFIRM_ACK; X25519 failure; CONFIRM_ACK tag failure or plaintext other than `ok`; a received `05 xx` during the handshake; after establishment any outer error (bad tag, counter not increasing, wrong type byte, value shorter than 25); the P4 letting the 4.5 s handshake expire | charged | never |
| Transport | Disconnect, Bluetooth off, the CCCD rules above, failed link-holder `connect`, notification refused/failed/uncertain/late, oversize value, TX counter exhaustion, event backlog, a handshake expiry after a local stall | no | never |
| Protocol | Authenticated inner failure: bad frame, flag, sequence or flow, inner HELLO (3 s), reassembly (2 s) or PONG (5 s) deadline, 150 s with nothing received from the P4, a 13th queued control message, the P4's own stream-0 RESET, a version mismatch (below) | no | when safe (the version signal for a mismatch), never answering the P4's RESET |
| Cancelled | Stop, Forget, a new secret (passphrase or device code), service shutdown, the background grace stop | no | RESET 14 when safe; RESET 18 (PAUSED) for the grace stop |

**Cooldown** (R14). One global window of 30 s on `elapsedRealtime` (it counts through sleep),
charged once per authentication end against the secret still in use (a failure against a secret
that has since been replaced charges nothing), before the admission slot is freed, and never
shortened by a later charge. While it runs, advertising is off and every CCCD gets 0x11. Saving a
new secret (a passphrase or a device code), **Retry**, or a Stop and Start clears it. Android never
sends REJECT. A handshake expiry is charged only when the stage was waiting on the P4 and Android's
own steps were done: CCCD answered within 1 s, each handshake notification completed within 1 s of
its submit, nothing outstanding (A-5). The page says "Authentication failed or timed out", never
"wrong passphrase", because a wrong key and a peer stall look the same. Transport, protocol and
cancelled ends charge nothing. A version mismatch (below) never charges it either (X2 v2
`p4_hello_v1`); it counts toward the mismatch latch instead.

**Encrypted RESET** (R7). A best-effort stream-0 RESET is sealed as one more DATA only when the
channel is established, HELLO_ACK's notification has completed (or the end is a version mismatch,
below), no submission is outstanding or unsettled, the link is not known to be down, the inner
sequence is not exhausted, and the end is not the P4's own RESET. Its code is the end's own: 14 for
Stop, Forget, a new secret or shutdown, 18 (PAUSED) for the background grace stop, otherwise the
failure's (for example 13 after 150 s of silence). Stop and Forget end the session before the app
console lets go of the link, so a CONSOLE_WANTED change cannot queue a LINK_STATE ahead of the
RESET. It goes out after the usual 30 ms gap; the app then disconnects about 200 ms after the stack
takes it and never waits for it to arrive. Every teardown ends with `cancelConnection` on the held
link unless the link is already down.

**Version mismatch** (firmware-009 §5.4, PL2). This app speaks inner version 2 only. When a frame
from the P4 before READY (its inner HELLO) carries another inner version, the app's first and only
inner frame, sent before any HELLO_ACK, is the version signal. In practice this is a P4 still on
phone link v1 firmware, which sends `01` in header byte 0. The signal is a stream-0 RESET 2 at
sequence 0 under a **v1** header byte, so that a v1 P4 can read it: exactly
`01 25 0000 00000000 0200 03 00 | 0200`. The session then ends as UNSUPPORTED_VERSION (kind
Protocol, code 2). It charges no cooldown, and the page shows nothing special between strikes. A
version error after READY is an ordinary inner failure (RESET 2 under the v2 header), not a strike.
The app counts mismatch ends in a row. After **3** it latches: it stops advertising, every CCCD gets
0x11, the status reads "Firmware does not match this app", and the page shows "HardwareOne's
firmware does not match this app. Update the app (or the firmware), or use direct mode." with
**Retry**. A READY session, Retry, Stop/Start, Forget this P4 or an app process restart clears the
streak. The streak is kept in memory only, so a service restart inside the same process keeps it.
Authentication and transport failures neither add to it nor clear it, as on the P4. Firmware from
before phone link v2 cannot carry this app's link: flash a v2 image, or use direct mode (`openble`),
which works with either. In the other direction, a 2.7.x app never reaches READY with a v2 P4. The
P4 counts its own strikes, and after three it stops reconnecting and reports the phone app as too
old until `phone start` (firmware-009 §5.4, §6.1, §9).

## Streams

Every inner frame carries `02` in header byte 0 (see [Inner protocol v2](#inner-protocol-v2) for the
frame, the flags and LINK_STATE).

- **Three stream slots, fixed by class:** 0–1 relay (one TCP connect through the phone each) and 2
  the app console (an OPEN of address type 4, port 1, which never becomes a socket and is never
  stored as a destination). HELLO and HELLO_ACK both carry max_streams 3. Both classes share one
  stream-ID space.
- **Relay OPEN order**, all before any DNS or TCP: relay forwarding off or no destination stored →
  OPEN_ERR 16 (ahead of the slot check, erratum 6) → both relay slots live → 9 → allowlist
  (byte-exact type/host/port) → 4 → VPN present → 5 → connect-thread cap → 10. Then one VPN-network
  DNS resolution (DNS names only; the first answer the tunnel routes), a route check, a socket bound
  to the VPN network, and **one** connect. DNS plus connect is bounded at 2.5 s from the reassembled
  OPEN (the agreed ceiling is 3 s). OPEN_OK only after the TCP connect; no retry, no second address.
- **Console OPEN order** (firmware-009 §6.2 #4): a limit outside 1–4096 or port 0, or an address
  length other than 0 → BAD_PROTOCOL → port other than 1 → 17 → CONSOLE_WANTED 0 → 16 → a console
  stream already live → 9. Otherwise OPEN_OK 4096 at once. The stream's records go straight to the
  app console, never through a socket or the VPN.
- **Console records** (firmware-009 §5.2, X4). The console stream's DATA carries records of
  `type u8 | flags u8 (bit 0 MORE) | len u16 LE | payload`. From the P4: INFO first and exactly once
  (≤ 256 B of JSON: firmware, model, line and binary limits), TEXT and BLOB (≤ 1024 B each, chained
  with MORE into one message of at most 4608 B), CARD and MIRROR (≤ 512 B, never inside a chain) and
  ABORT (cuts an open chain). From the phone: COMMAND (one CLI line, 1–511 B, no line feed) and
  BINARY (one OTA frame, 13–489 B, starting `00 'HW1OTA' 01`), with at most 8 BINARY records in
  flight (PL9). Unknown types and the reserved TICKET are skipped; a record that breaks these rules
  is malformed and gets stream RESET 1.
- **IDs** are nonzero and strictly increasing across both classes; gaps are allowed and skipped IDs
  are retired. A non-OPEN frame for an ID above the high-water mark is a session error. Only inner
  sequences are contiguous (the inner 32-bit sequence stops at 0xFFFFFFFE).
- **Flow control:** 4 KiB ring per direction per stream. A relay OPEN_OK grants the design's initial
  1024 (as in the firmware's goldens), and the console's grants 4096. Every later credit to the P4
  is `consumed + 4096` (Q11), coalesced at 512 bytes or 100 ms. For a relay stream *consumed* means
  accepted by a TCP write. Console DATA counts as consumed the moment it arrives, because it goes
  straight to the console, so console credit never waits on the app. Outbound console records go
  into the ring whole or not at all. Grants from the P4 above `sent + 4096` or below a previous
  grant are flow errors.
- **Sending order:** control frames go first, in order. At most 12 are queued; CREDIT, LINK_STATE
  and PONG are updated in place, and a 13th ends the session with NO_RESOURCES. DATA follows,
  round-robin over the relay slots, with the console taking one frame after every three relay
  frames while both have data.
- **Ends.**
  - **Relay:** TCP EOF → FIN with the exact byte count after all DATA. The P4's FIN →
    `shutdownOutput()` after queued writes. Relay streams end with RESET, never CLOSE.
  - **FIN from the P4 on the console** is BAD_PROTOCOL; the phone never sends one there.
  - **The P4's CLOSE** gets CLOSE_ACK and purges anything queued for that stream; no OPEN_OK or
    OPEN_ERR follows it.
  - **CLOSE reasons:** a relay CLOSE is 0 or 1 (1 is the P4's normal end of every request). On the
    console the P4 sends 1 error, 2 renewed (`bledisconnect`, OLED *End console*), 3 console off
    (`bleconsole off`), 4 not wanted (it saw CONSOLE_WANTED fall) or 5 revoked. A CLOSE above 1 on a
    live relay ID, or above 5 on the console, is BAD_PROTOCOL. A CLOSE 0–5 on an ID the phone
    refused, reset or retired gets CLOSE_ACK (§6.2 #2, PL10).
  - **Android's CLOSE** is used only on the console and always carries reason 0. The ID retires at
    the P4's CLOSE_ACK, or when the P4's own CLOSE crosses it. The app sends it when you detach,
    when the app's console goes away (swiped from recents), when no INFO record comes within 20 s of
    OPEN_OK, and for a stream that began under an earlier console.
  - **A malformed console record** gets stream RESET 1 instead (§6.2 #6).
- **PING.** The phone sends a relay PING only while a relay stream is open, after 5 s without any
  frame from the P4; its PONG is due within 5 s. The phone never sends a link PING. The P4 sends one
  after 60 s of RX or TX idleness (PL12), and the phone answers every PING at once (an unsent PONG
  takes the newest cookie). 150 s with nothing received ends the session (DEADLINE), which bounds a
  stale READY.

| Code | Name | Sent by Android when |
| --- | --- | --- |
| 1 | BAD_PROTOCOL | malformed or out-of-order frame (session RESET); stream RESET for a malformed console record |
| 2 | UNSUPPORTED_VERSION | inner frame version ≠ 2: in the P4's inner HELLO as the version signal (above, under a v1 header), after READY as the session RESET |
| 4 | TARGET_DENIED | OPEN_ERR: destination is not the approved one. RESET/OPEN_ERR: relay streams ended by a destination change or Remove destination |
| 5 | VPN_UNAVAILABLE | no VPN covering this app, Network permission off, socket bind refused, tunnel has no DNS server it routes (DNS names), resolved address not routed; relay streams ended by VPN loss or a route change |
| 6 | DNS_FAILED | resolution through the VPN failed |
| 7 | CONNECT_FAILED | TCP connect failed |
| 8 | CONNECT_TIMEOUT | DNS + connect over 2.5 s |
| 9 | BUSY | both relay slots live, or a second console OPEN |
| 10 | NO_RESOURCES | four connect attempts (live plus abandoned DNS lookups) outstanding; a 13th queued control message (session RESET) |
| 11 | TCP_IO | stream RESET: socket read/write failed (the other relay stream and the console survive) |
| 12 | FLOW_VIOLATION | DATA beyond credit, bad CREDIT |
| 13 | DEADLINE | reassembly or PONG deadline, 150 s with nothing received (an inner-HELLO timeout ends silently: no HELLO_ACK went out) |
| 14 | CANCELLED | session RESET on Stop, Forget, a new secret, shutdown. Never sent as OPEN_ERR today; reserved for a local cancellation |
| 16 | SERVICE_OFF | OPEN_ERR: a relay OPEN while relay forwarding is off or no destination is stored, or a console OPEN while CONSOLE_WANTED is 0; a LINK_STATE with the current flags follows it. RESET (OPEN_ERR while still connecting): relay streams ended by switching relay forwarding off, sent after the LINK_STATE that carries RELAY_ON 0. The session continues |
| 17 | UNSUPPORTED | OPEN_ERR: a console OPEN on a port other than 1, or one the phone cannot serve (the P4 does not try again that session) |
| 18 | PAUSED | session RESET when *Keep the link in the background* is off and its grace stops the link. The P4 treats it as a normal end, not a mismatch strike |

Code 3 (NOT_AUTHORIZED) appears only locally, as the last-end reason after a REJECT; 15 (display
priority) is the P4's. Codes 1–18 are known on the wire (OPEN_ERR, stream RESET and stream-0 RESET
alike); 19 and above are BAD_PROTOCOL. Every OPEN_ERR goes before OPEN_OK, and no DATA is sent on a
stream before its OPEN_OK, so no HTTP byte has passed the phone when a relay one is sent.

## Configuration changes

**Relay forwarding switch.** Off is one engine step. The gate turns false, the phone's LINK_STATE
(RELAY_ON 0) is queued first, and every live relay stream then ends with code 16 (OPEN_ERR while
connecting, RESET once open). Every later relay OPEN gets OPEN_ERR 16 before the slot check and the
allowlist. Once the P4 sees RELAY_ON 0 it stops choosing the phone path for new requests. A request
already written when its stream is reset fails with no Wi-Fi retry; one still in its TLS handshake
may try Wi-Fi once (firmware-010 §3). The session, the console stream, stream IDs and sequences
carry on. On: the gate admits again, and LINK_STATE carries RELAY_ON 1 once a destination is stored
and the network is usable.

**Destination only** (FW-3). *Change destination* and *Remove destination* keep the secure channel.
The runtime thread is the single owner. It swaps the allowlist that OPEN admission reads and bumps
the target generation. Then, under the engine lock, a fall of RELAY_ON is announced first, and every
live relay stream ends: OPEN_ERR 4 until its OPEN_OK has started going out, RESET 4 after. Its ring
buffers and every not-yet-started control frame for it (OPEN_OK, CREDIT, FIN) are dropped, so
nothing but that RESET is sent for it again, and its socket is closed. The console stream is never
touched. Each socket result carries {session generation, target generation, stream ID}; a mismatch
is dropped and the socket closed. Stream IDs are never reused, so the P4 must OPEN a new ID for the
new destination, and no old byte can reach it. The stream-ID high-water mark, outer counters and
inner sequences carry on. While the link is stopped the stored destination is simply replaced.
*Remove destination* is the same step with no new destination: RELAY_ON falls to 0, live relay
streams end with code 4, and later relay OPENs get OPEN_ERR 16.

**Authority changes** end the session: a new secret, Forget and Stop. A new secret is a passphrase
or pairing with a device code. The old PSK stops admitting and advertising at once, then a
best-effort RESET 14 and a disconnect follow. The new PSK is derived, and only then is the cooldown
cleared. Change the secret on both sides. On the P4, `phone secret <passphrase>` sets a passphrase
(no console stream), and `phone pair new` (or OLED Bluetooth → Phone → **New code and pair**) makes a new
device code and opens its pairing window; either drains its pipe and removes its pairing. After
`phone secret`, run `phone pair` there again. After `phone pair new`, type the code under **Pair
with a device code** while HardwareOne shows it (at most 3 minutes).

**Forget this P4** deletes this phone's secret (and its device-code mark), destination and
last-authenticated time, stops the link and clears the version-mismatch streak; the relay switch and
the background setting stay. It cannot remove anything stored on the P4. There, `phone forget`
(serial or OLED admin) removes the pairing, and `phone secret clear` (serial, super admin) also
clears the passphrase. Neither touches an Android Bluetooth bond; a stale one left by an earlier
build is removed in Android's Bluetooth settings (see Setup).

## Passphrase and device code

`PipeSecret.normalize` takes either. A text that parses as a **device code** is stored as that code.
Anything else is a passphrase, and it must be exactly what the P4's serial command `phone secret`
stores unchanged, so both sides derive from the same bytes.

**Device code** (firmware-009 §5.5, PL5, PL7). The P4 makes it with `phone pair new` or OLED
Bluetooth → Phone → **New code and pair**, and shows it once as `XXXX-XXXX-XXXX-XXXX`. On the phone,
**Pair with a device code** checks it as you type and enables **PAIR** only for a valid code. A
valid code typed into the passphrase field is treated the same way.

1. Trim outer ASCII whitespace, upper-case ASCII letters, drop `-` and spaces anywhere, and read I
   and L as 1 and O as 0. Any other character, U and everything outside ASCII included, means "not
   a code".
2. Exactly 16 symbols of `0123456789ABCDEFGHJKMNPQRSTVWXYZ` must remain.
3. The 16th is a check symbol over the other 15 (GF(2⁵), modulus x⁵+x²+1, α = x). It catches any
   single wrong symbol and any swap of two different symbols (erratum 8), so a single typo or a
   swapped pair is refused before the code is used.

A valid code skips the passphrase rules below. PBKDF2 runs over its 16 canonical ASCII symbols (no
dashes), exactly as the P4 stores it. Only a device code lets the phone want the console stream
(CONSOLE_WANTED); a passphrase link carries no console stream. The P4 likewise offers the console only for a
secret it made itself, and only with `bleconsole` on, so a code typed into `phone secret` gives
no console stream there.

**Passphrase.** Checks, in order:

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

PBKDF2 runs over exactly the resulting bytes. Refusal messages never contain the input, and the
field is masked by default and never saved in instance state. The P4 itself checks byte length
only (it does not validate UTF-8) and a settings restore there bypasses its policy, so a P4 secret
outside these rules may be impossible to enter on Android; the app never claims otherwise.

## Storage

| Item | Where |
| --- | --- |
| Link secret: the normalised passphrase bytes, or a device code's 16 canonical symbols | `SecretBox` alias `hw_pipe_key` |
| Approved destination (`{"v":2,"type","host","port"}`) | `SecretBox` alias `hw_pipe_config` |
| `enabled`, `relay_enabled`, `link_background`, `secret_is_code` (written with the secret: whether it is a device code), last authenticated time, secret/destination versions | plain app preferences |

- Each `SecretBox` is a separate non-exportable AES-256-GCM Keystore key (StrongBox when present).
  The pipe shares no key with the console passphrase or the login credentials.
- **CONSOLE_WANTED is decided from the secret itself.** The running link reads the stored bytes and
  wants the console only when they are a valid code's 16 canonical symbols; `secret_is_code` is a
  record of the same fact, not the gate.
- **No P4 address and no P4 enrollment marker** are stored. "Last authenticated link: <time>" is
  the wall-clock time of the last local READY, not a claim that the P4 stored anything.
- **Migration.** A record from the earlier bonded design (alias `hw_pipe_enrollment`) is read once:
  only its destination is kept (re-validated as an OPEN target), and its address and time are
  dropped with it. The secret has to be entered again, or pair with a device code.
- **From 2.7.x.** A stored passphrase keeps working for relay against a v2 P4, which does not offer
  the console stream for it. In glasses mode with `blesecret` set on both sides, the console then
  attaches over the link as a GATT client (design A) until you pair with a device code. *Open
  console when the phone link is up* is stored with the console's settings, not here (default on).
- **Readable while locked after the first unlock.** The keys need no unlocked device and no user
  authentication, deliberately, so a restart while the phone is locked can still serve. Before the
  first unlock after a reboot, nothing runs.
- **Upgrade defaults.** The first read after updating to the build with these settings stores them
  once: `relay_enabled` = a destination is stored (every 2.7.x pipe relayed), `link_background` =
  on. A stored value is never replaced.
- `allowBackup="false"`, and the Keystore keys do not survive backup or device migration anyway.
- The destination is shown only on the pipe page; the notification and logs never contain it.

## VPN loss

Losing the VPN does not end READY (F5). The app closes the affected sockets and ends their relay
streams (RESET 5 when open, OPEN_ERR 5 while connecting). RELAY_ON 0 then goes out as LINK_STATE, so
the P4 stops choosing the phone path. The authenticated pipe and the console stream stay up, and
advertising is not affected. Until a route returns, every relay OPEN that still arrives gets
OPEN_ERR 5 before any DNS or TCP; nothing is buffered for later. When the network is usable again,
RELAY_ON goes back to 1. The status reads "Phone link · Ready · relay on · network unavailable"
(also when the GrapheneOS Network permission is off, which the app re-reads every second). When the
same VPN network's routes change, each stream whose address the tunnel no longer routes is reset
with 5. Dropping the pipe instead would cost the P4 its reconnect backoff after the VPN returns.

## Lifecycle and recovery

The link stays **enabled** through transient problems; only Stop phone link and Forget this P4
disable it (FW-1). No restart or recovery-latency guarantee is claimed.

**Keep the link in the background** (on by default, and on after an update from 2.7.x):

- **On**: as below. The service runs while the link is enabled, also with the app closed, and the
  boot/update receiver and the sticky restart bring it back.
- **Off**: the link runs while an activity of the app is visible. After the app's last `onStop` the
  service stops after a **5 min** grace, unless a relay stream is live or something holds the link
  through `PhonePipe.holdForeground`. An open console stream does not keep it. `holdForeground` is a
  hook for a later OTA integration and nothing takes it yet, so with this setting off keep the app
  open during a firmware update over the phone link. The service stops as soon as neither holds.
  Its session then ends with a best-effort stream-0 RESET 18 (PAUSED) rather than Stop's 14; the P4
  treats that as a normal end, not a mismatch strike, and reconnects on its usual ladder once the
  link runs again. The link stays enabled: opening the app starts it again, and returning within the
  grace is instant. Nothing restarts it behind the app's back (no boot/update start, no sticky
  restart). With relay forwarding on, the page says relay then works only while the app is open and
  for 5 minutes after you leave it.

**The console stream** follows CONSOLE_WANTED (see
[App console over the pipe link](#app-console-over-the-pipe-link)), not the service. Once the app
has been hidden for 30 minutes with no commands or replies over the stream in that time (cards and
mirror lines do not count), CONSOLE_WANTED falls, the P4 closes the stream (CLOSE 4) and the link
stays. Swiping the app from recents closes the stream at once with the phone's CLOSE 0,
CONSOLE_WANTED 0 going first. Every new link starts a fresh, signed-out console session (there are
no resume tickets yet), so log in again, or let auto-login run, after a Bluetooth toggle, an app
kill or a return from direct mode.

The table describes *Keep the link in the background* on.

| Event | What the app does | User action |
| --- | --- | --- |
| Phone reboot | `PipeBootReceiver` on `BOOT_COMPLETED` starts the service if enabled; that broadcast comes after the first unlock | Unlock once after every reboot, including GrapheneOS auto-reboot |
| App update | `MY_PACKAGE_REPLACED`, same start | None |
| Process death | Sticky restart if enabled. If Android refuses the background start, the link stays enabled and a "Phone link paused — Tap to resume" notification is posted | One-time: battery **Unrestricted**. Otherwise tap the notification or open the app |
| App opened | An enabled link with a secret restarts without a Start tap (Nearby devices granted) | None |
| Bluetooth off → on | The session ends (transport) at TURNING_OFF/OFF, the console lets go, and the server and advertiser close. At ON exactly one GATT server is opened (`AdapterCycle`). After an OFF the app saw, a server the 1 s tick already opened is kept. Only a server that outlived a stack restart whose OFF never arrived is closed and reopened. The P4 readmits the phone on its reconnect ladder (5 s, 15 s, then 30 s) and reopens the console stream | Turn Bluetooth back on; log in to the console again |
| Nearby devices withdrawn | Paused: server closed, still enabled; resumes within about a second of the grant | Grant it again |
| VPN down → up | READY kept: relay streams end with 5, RELAY_ON 0 goes out as LINK_STATE, relay OPENs that still arrive get OPEN_ERR 5, and the console stream stays up; RELAY_ON returns to 1 with the network (above) | Always-on VPN, with this app not excluded |
| Locked / Doze, idle READY | Foreground service keeps network access; handshake wake lock; suspend-inclusive clocks. The P4's link PING after 60 s of idleness keeps the link checked; an idle link holds no wake lock | None |
| Stop phone link (page or notification) | Disabled; best-effort RESET 14; everything closed. On the page, **STOP PHONE LINK** first asks "Stop the phone link?", says that the app console and relay forwarding both stop, and points to the Relay forwarding switch for stopping relay alone; **CANCEL** keeps the link running. The notification's **Stop** acts at once | Start again |
| Force stop / Task Manager stop | Nothing runs until the app is opened, then an enabled pipe resumes | Reopen the app |
| Battery "Restricted" | Android stops the service in the background; the pipe stays enabled, the page shows the stop and the "Tap to resume" notification is posted | Do not choose it. Otherwise open the app (or tap the notification) to resume |

Notes:

- Restarts after process death take at least 1 s, longer under memory pressure, may wait until a
  locked phone next wakes, and a crash loop pushes them out to 30 min (AOSP source, not measured).
  Tap-to-resume is a visible fallback, not a pass.
- If the GrapheneOS Bluetooth timeout is on, Bluetooth turns off when no GATT device is connected
  and nothing turns it back on. Leave it off.
- A 5 s wake lock is taken synchronously when a session is admitted and when a relay stream's OPEN
  is admitted, and for console traffic at most once every 5 s. The partial wake lock then covers
  admission until READY and any teardown (capped at 15 s), and live relay streams (capped at 10 min,
  re-taken only if stream bytes moved or a new stream opened). The console stream never holds it.

## Status wording

The page and the Settings card show `PhonePipe.summary`: "Phone link · " and the state below. The
notification, titled "Phone link", shows the state alone (`PhonePipe.status`).

| Shown | Meaning |
| --- | --- |
| Off / Off · not set up | Not running (or the reason it did not start) |
| Not set up | No link secret (passphrase or device code) |
| Enter the phone link passphrase again (the stored one cannot be read) | A secret is stored but this phone can no longer read it (for example its Keystore key is gone) |
| Firmware does not match this app | Three version-mismatch ends in a row latched it; not advertising until Retry, Stop/Start or Forget |
| Paused · allow the Nearby devices permission / Paused · Bluetooth off | A Bluetooth prerequisite stops the BLE service; still enabled |
| Waiting for HardwareOne | Advertising |
| Starting… (or Android's reason) | Not advertising for another reason: the server is opening, a session is ending, or Android refused the server or advertising (retried with backoff) |
| Authenticating | A candidate is admitted; HW1-PIPE-v1 handshake running |
| Secure channel up | CONFIRM_ACK verified; HELLO_ACK not yet completed locally |
| Ready (phone side) · … | HELLO_ACK's notification completed locally; the P4 has sent no OPEN (relay or console) this session |
| Ready · … | The P4 has sent at least one OPEN this session. With the console stream offered and wanted, that is its console OPEN right after READY |
| … · relay off | Relay forwarding is switched off |
| … · relay on | Relay forwarding is on with a destination |
| … · relay on · no destination | The switch is on but no destination is stored: relay OPENs are refused (16) |
| … · relay on · network unavailable | No VPN covers the app or the Network permission is off |
| … · N streams | N relay streams are live (the console stream is not counted) |
| Authentication failed or timed out · retry in N s | Cooldown running after an authentication failure or timeout |

The console's state is not part of this line. The page shows it in its *Console* row, and *Console
stream* says whether HardwareOne offers the stream ("offered by HardwareOne", or "not offered (needs
a device code and bleconsole on)"). READY is local readiness: it does not prove the P4 consumed
HELLO_ACK or committed anything. "Relay reachable" is never a state.

Diagnostics (endpoint-free): Bluetooth and advertising state, session stage, the app console's state
and whether the console stream is offered, VPN covering this app (while relay forwarding is on),
cooldown seconds, the session id (corr), ATT MTU / inner frame, sessions, live relay streams, OPENs
this session / connected, frames in/out, bytes to relay / to device, last OPEN → OPEN_OK and OPEN →
OPEN_ERR times, OPEN_ERR and stream RESET counts by code, streams ended by HardwareOne (RESET /
CLOSE), the last session end (kind · error and code) and stale callbacks dropped (engine / retired
server).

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
   phone running the phone link would be tried, fail authentication and trigger the cooldown. A
   known limitation of the design.
6. **Advertising is probabilistic** against the P4's short passive scan, so a scan can miss the
   phone.
7. **VPN app and lockdown cannot be verified.** A normal app cannot identify the VPN app or read
   always-on/lockdown state, so the page says "VPN covering this app", not "WireGuard". What the app
   enforces: a VPN network that covers it, sockets bound to it before any lookup, DNS only when the
   tunnel routes its DNS servers, a route check on the chosen address, stream teardown on loss or
   replacement and a per-stream re-check on route changes. A Private DNS hostname server cannot be
   checked.
8. **DNS lookups cannot be interrupted.** A lookup still running at the OPEN deadline is abandoned
   (OPEN_ERR 8); with four connect attempts outstanding, further relay OPENs get OPEN_ERR 10. The
   console stream never connects anything, so it is never refused for this.
9. **Background starts are restricted.** A background restart can be denied; the boot/update
   broadcasts and a notification tap carry a temporary allowance, and battery Unrestricted makes
   the sticky restart allow-listed.

## Qualification — phone link v2 (2026-10-20)

Run on a Pixel (GrapheneOS) with this app against a HardwareOne P4 on a phone link v2 image, in
glasses mode (`blemode client`) with the glasses and the ring connected and the P4's Wi-Fi off for
the relay rows. Row IDs are the phone link test plan's (H1–H12, R2); the exchange note is
android-015.

**Passed:**

| Row | What ran | Result |
| --- | --- | --- |
| H1, passphrase link | A passphrase set with `phone secret`, and `blesecret` on both sides | The P4 did not offer the console stream. The console attached over the link as a GATT client (design A): MTU 244, Secure Channel v1, auto-login. The automatic attach on the ready edge worked with *Open console when the phone link is up* on. |
| H1, device code | A code made on the P4's OLED, typed under **Pair with a device code** | Admitted about 9 s after `phone pair`. *Console stream: offered by HardwareOne*. The console card showed the board model from INFO, MTU 244 and Secure yes, and auto-login ran. |
| H2 | Console commands over the v2 stream with the glasses and the ring up | `help` (the full menu), `help all`, `files json "/"` (a multi-record JSON reply), `ring status json`, `blestatus`, `bleconsole status`; replies in about 1–4 s. |
| H3, relay off mid-chat | Relay forwarding switched off while a chat's request was in flight over the phone | The relay stream (OPEN → OPEN_OK about 0.1 s, request sent) ended with RESET 16. The P4 recorded the request as failed after send, with no Wi-Fi retry, and the glasses reported the outcome as unknown. The session stayed up. |
| H3, chat over the phone | A chat with relay forwarding on | Completed in about 8 s; OPEN → OPEN_OK about 70 ms; the stream ended with the P4's normal CLOSE 1. |
| H3, relay toggles beside the console | Relay off, on and off again a few seconds apart, between console commands | The console stayed signed in, `help all` printed in full before and after, and there were no link events. |
| R2 | The link started with relay forwarding off | The console stream opened and signed in. |
| H4, `bledisconnect` | Run on the P4 | The console stream ended with CLOSE 2 ("Session renewed; log in again"). A fresh signed-out stream opened at once and auto-login ran. The link stayed up. |
| H4, `bleconsole off` / `on` | Run on the P4 | CLOSE 3 ("Console turned off on the device"). After `on`: a new stream, INFO, signed out, then auto-login. |
| H4, swipe from recents | *Keep the link in the background* on | The phone's CLOSE 0, with CONSOLE_WANTED 0 first. The link and the service stayed up. Reopening the app gave a fresh stream and auto-login. |
| H4, idle logout | The app hidden for about 25 minutes | The P4 ended the login after its idle time. Reopening showed the *Session expired* offer (no automatic login after an expiry, by design). Logging in from it worked, and the link stayed up. |
| H6, Bluetooth off / on | Phone Bluetooth toggled | The session ended as transport. A new server was advertising about 1 s after Bluetooth came back, and the P4 readmitted the phone about 33 s after it, on its reconnect ladder. The console reopened (log in again). |
| H6, app kill | The app process killed | Sticky restart about 2 s later, advertising about 15 s and readmission about 30 s after the kill, all without opening the app. |
| H8, `openble` and back | Direct mode, then `openg2 saved` | Direct: scan and connect, MTU 517, Secure Channel v1, login, no "via phone link". After `openg2 saved` the direct client dropped and the P4 readmitted the phone about 27 s later. The console moved back to the v2 stream, and auto-login ran. |
| H10, version mismatch | Counted, not run against this app | The P4's half ran on hardware on 2026-10-19 against a scripted test phone built from the firmware sources: RESET 18 is no strike, three version signals latch the P4's "phone app too old", and `phone start` lifts it. The phone's half needs a P4 speaking inner version 1, which means reflashing an older image. It is covered by the fixture replays (X2 v2 `p4_hello_v1`, `version_reset_v1_header`) and the JVM latch tests. |

**Link drops seen** (radio or P4 side, no app fault; each recovered by itself):
- twice, the P4's PONG deadline, when one of its link PINGs never reached the phone (about 1 and 3
  minutes after READY);
- once, the phone's 150 s silence rule, ending a link the P4's Bluetooth stack had already dropped;
- later that day, twice, a P4 frame that the P4's Bluetooth API had accepted never reached the
  phone. The next frame's inner sequence was one ahead, so the phone ended the link with
  BAD_PROTOCOL and a stream-0 RESET, as the contract requires, and the P4 reconnected. Where the
  frame was lost, below both apps, is being traced on the P4 side.

**Changed after the run:**
- After Bluetooth comes back on, exactly one GATT server is opened (`AdapterCycle`, with JVM tests).
  The run's build briefly opened a second one, which would have dropped a P4 connect landing in that
  fraction of a second.
- **STOP PHONE LINK** asks "Stop the phone link?" first and says that the app console and relay
  forwarding both stop. Use the Relay forwarding switch to stop relay alone.
- The Devices and Status pages fetch the battery reading at most every 2 minutes (it was every 6 s
  and 3 s). Each fetch is traffic on the link, and HardwareOne moves the link to its fast connection
  parameters for a while after any traffic, so the short poll kept switching them.

Checked on the phone afterwards: a Bluetooth off and on, and the Stop confirmation, where **CANCEL**
kept the link running.

**Known:**
- Every new link (a Bluetooth toggle, an app kill, a return from `openble`) needs a fresh console
  login: there are no resume tickets yet.
- At the start of the run, *Open console when the phone link is up* was found off although its
  default is on; the cause is not known. Check it before a run.

**Not yet covered:**
- H5: a 4 MB OTA over the console stream (at most 8 BINARY records in flight) and over the direct
  path, with the accessories active;
- H7: an overnight soak with the console open and with it backgrounded (battery, wake locks, idle
  connection parameters, the Service Changed count);
- H9: phone-client mode (`blemode phone-client`) with this app;
- H11: a wrong code, a rogue advertiser, another app adding a GATT service;
- H12: everything at once (record throughput and lens latency);
- the rest of H2–H6: lens latency during a map download; BLOB (`fileread … bin`), CARD and MIRROR
  records over the stream; VPN loss and a chat during a download; a phone reboot; out of range; the
  background-off return time;
- the phone link controls: Remove destination mid-session; *Keep the link in the background* off
  (the 5 min grace ending with RESET 18, the restart on opening the app, no boot/update/sticky
  restart); the phone's own mismatch latch (advertising stops, Retry) against a P4 speaking another
  inner version;
- carried over from the v1 run: a shielded silent loss (the stale-READY window), a real low-memory
  kill, two concurrent relay streams, more than one advertising phone.

## Qualification — phone link v1 (2026-10-17)

Run with the build released as app 2.7.0 on a Pixel (GrapheneOS, Android 17) against a HardwareOne
P4 whose firmware includes the stage-4 pipe (inner version 1), the phone-reconnect fix and the
MTU-after-discovery fix, in G2-client and phone-client mode. This app no longer speaks inner version
1, so these results are kept as history: the v2 run above repeated the Bluetooth toggle, app kill
and relay rows on the current wire.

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

**Not yet covered:** see *Not yet covered* under the phone link v2 qualification above, which
carries over this run's open rows (overnight soak, shielded silent loss, low-memory kill, two
concurrent relay streams, more than one advertising phone). The console over the link and relay
forwarding off and on mid-session were covered on 2026-10-20 (H1–H4).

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

**Phone link controls** (P1; step 12 run on 2026-10-20 as H3, steps 13–16 not yet run):

12. Relay forwarding off mid-session → LINK_STATE (RELAY_ON 0), then live relay streams RESET 16;
    new relay OPENs get OPEN_ERR 16 (the P4 tries Wi-Fi if no request byte was written); the session
    and the console stay up. On again → OPENs admitted.
13. Remove destination mid-session → LINK_STATE (RELAY_ON 0), live relay streams end with code 4,
    relay OPENs get OPEN_ERR 16, the link and the console stay up.
14. *Keep the link in the background* off, leave the app for more than 5 min with no relay stream →
    the service stops (RESET 18); reopen the app → the link restarts without a Start tap.
15. *Keep the link in the background* off, then reboot, app update and process kill → the link does
    not restart until the app is opened.
16. Three inner HELLOs with another inner version (a P4 on phone link v1 firmware) → the version
    signal each time, no cooldown and no special status between strikes, then the latch: advertising
    stops, the status reads "Firmware does not match this app" and the page shows Retry; Retry
    advertises again.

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
`com.hardwareone.console` install and its data are untouched. The test install has its own secret,
destination, Keystore keys, permissions and battery setting; set them up separately, and make sure a
per-app VPN configuration includes its package name. Run the phone link in only one install at a
time: both would advertise the same service UUID, and the P4 takes the first it finds. An install
older than 2.8.0 speaks inner version 1, so a v2 P4 that finds it first counts a version strike
(three latch the P4's "phone app too old"). The same build carries both console paths: the v2
stream when the P4 offers it, otherwise the GATT-client attach (design A, PL14).

## Qualification log

The pipe writes one JSON object per line to app-private storage (`files/pipe/qualification.jsonl`,
rolled over at 512 KiB), exported from the pipe page (**EXPORT LOG**) and cleared with **CLEAR LOG**:

| Line | Fields |
| --- | --- |
| `run` | `elapsed_ms`, `app`, `last_exit` (one per service start; the previous process's ApplicationExitInfo reason, code, importance and time, no description) |
| `session` | `corr`, `ready_ms`, `end_ms`, `end_kind` (`auth` / `transport` / `protocol` / `cancelled`), `end_code` (the end's error code, read together with `end_kind`: for example 2 for a version mismatch, 13 for a deadline, 14 for Stop, Forget or a new secret, 18 for the background grace stop; a link loss or Bluetooth off is `transport` with 14), `authenticated`, `unsettled`, `stale_callbacks`, `retired_instance_callbacks` |
| `stream` | `corr`, `id`, `open_to_result_ms`, `result` (`open_ok` / `open_err:<code>` / `none`), `end` (`close:<0–5>` / `reset:<code>` / `session_end` / `none`), `bytes_to_p4`, `bytes_from_p4`, `peer_reset`, `peer_close` |
| `counters` | written at export: per-code OPEN_ERR and RESET counts and session totals for the running pipe |

`corr` is the P4's pipe HELLO nonce as wire-order hex, the same string line 1 of `relay status`
(`Relay: phone up corr=…`) and the P4's `LLM_PATH` records print; the pipe page's Diagnostics show
the current one ("Session id (corr)").
Times are `elapsedRealtime`, so match the two sides by `corr` and stream id. No line holds an
endpoint, address, secret or content.

Console streams are logged like relay ones, and no field tells the two apart. `close:0` with
`peer_close` false is the phone's own console CLOSE. `close:2`–`close:5` are the P4's console
reasons (see [Streams](#streams)); `close:1` is the P4's normal end of a relay request, or a console
error. `reset:16` is a relay stream ended by relay off. `open_err:16` is a refused OPEN of either
class, and `open_err:17` a refused console OPEN. Byte counts are DATA body bytes.

## Tests

```bash
./gradlew :app:testDebugUnitTest --tests 'com.hardwareone.console.pipe.*'   # the phone link
./gradlew :app:testDebugUnitTest                                               # everything
```

On 2026-10-20 all 1318 JVM tests of the app passed (no failures, none skipped). 1163 are in
`app/src/test/java/com/hardwareone/console/pipe/`, 86 in `…/ble/` cover the split console core and
its transports, and 69 are elsewhere (7 for the console's Secure Channel v1 in `…/security/`, 62 for
other app models in `…/ble/`).

Phone link (`pipe`, 1163):

| Suite | Tests | Covers |
| --- | --- | --- |
| `PipeSessionWireTest`, `PipeSessionStreamTest`, `PipeExhaustionTest` | 77, 57, 4 | the v2 inner protocol at P (64/244/247/517): HELLO with three streams and only CONSOLE_OFFERED, HELLO_ACK, sequences, reassembly, PING/PONG, relay streams, credit, FIN/CLOSE rules, Q12 stream IDs, the 12-message control queue, bounds |
| `PipeEngineTest`, `PipeEngineRoutesTest` | 31, 6 | TCP streams, credit, FIN/CLOSE, retirement, no replay, route rechecks, over the encrypted harness |
| `PipeEngineSecureTest` | 42 | the handshake and first DATA through the engine against an independent fake P4, pacing, completion statuses, REFUSED / UNCERTAIN / blocked submissions, the 2 s deadline on both clocks, stale completions, every PipeEnd kind and the RESET rules, MTU 64 sizes, stages, retarget and VPN loss |
| `PipeEngineResetAndReadinessTest` | 5 | the teardown RESET never delaying the disconnect, readiness only after the last HELLO_ACK fragment |
| `PipeEngineLinkTest` | 9 | the link without relay: OPEN_ERR 16 before the allowlist, relay off mid-session (LINK_STATE RELAY_ON 0 ahead of RESET 16 even inside the spacing, session kept), the version signal `01 25 0000 00000000 0200 03 00 \| 0200` as the first inner frame for any other inner version, a version error after READY (no strike), the latch fed by engine ends |
| `PipeEngineConsoleTest` | 12 | the console stream: OPEN_OK 4096 at once with no connect, records in order, 16 plus a LINK_STATE while unwanted, 17 and 9, the phone's CLOSE 0 with CONSOLE_WANTED 0 ahead of it, stream RESET 1 for a malformed record, credit, the P4's LINK_STATE, relay operations never touching it, RESET 18 on the grace stop, the 150 s silence |
| `PipeSecureChannelTest` | 30 | the firmware's MTU-247 JSON fixture byte for byte (HELLO, CONFIRM, both DATA values, key schedule recomputed independently), every applicable case of the firmware's channel harness, low-order points, REJECT, unsigned counters at 2^63−1 / 2^63 / 2^64−2 / 2^64−1, TX exhaustion, wiping |
| `PipeFixtureX1V2SessionsTest` | 7 | the firmware's X1 v2 sessions at MTU 64/244/247/517 byte for byte, including console records, every CLOSE reason and the PAUSED end |
| `PipeFixtureX2V2NegativeTest` | 10 | every X2 v2 vector classified: the P4's values replayed and Android's answers decrypted, the phone's values reproduced byte for byte, the v1-header version signal for a v1 HELLO, `console_open_while_unwanted`, `console_close_2_after_reset_1`, OPEN_ERR 16 with relay off |
| `PipeV2HandshakeGoldenTest` | 3 | the v2 golden: the unchanged HW1-PIPE-v1 handshake, then its inner HELLO_ACK |
| `PipeFixtureX1SessionsTest`, `PipeFixtureX2NegativeTest` | 3, 27 | the frozen v1 fixtures: a v1 P4 gets the unchanged handshake and then the version signal at every MTU; the outer-channel vectors (AUTH ends, no REJECT, one disconnect, encoder parity) |
| `PipeFixtureX3PassphraseTest` | 39 | all 32 X3 texts: accept/reject, stored bytes and PSK identical to the P4's |
| `ConsoleRecordsTest` | 93 | X4's console records: the codec and receiver (INFO first, chains and the 4608-byte cap, ABORT, unknown and reserved types, malformed cases) |
| `PipeCodeTest` | 550 | X4's 535 device-code inputs (canonical and display forms, refusal reason, stored bytes, PSK), plus contract cases: an independent GF(2⁵) check, every wrong symbol and swap refused, ASCII-only normalisation, no X3 passphrase read as a code |
| `ConsoleEndpointTest` | 9 | the in-memory console endpoint: records then CLOSE in stream order, refused sends hearing when room frees, the dispatcher routing by address type and refusing crossings |
| `PipeAttPolicyTest`, `PipeSecretTest`, `PipeConfigTest`, `PipeCooldownTest`, `PipeTargetTest` | 22, 26, 15, 9, 44 | ATT decisions, passphrase bytes (incl. the fixture PSK), records and migration, cooldown, destinations |
| `PipeLogRecordsTest` | 9 | stream and session records and the JSON line shapes of the qualification log |
| `PipeLinkGateTest` | 8 | the console link gate: a late "ready" after its session's clear is refused, a clear never removes a newer session's link, sessions ≤ 0 never publish |
| `PipeVersionLatchTest` | 6 | which failures set versionMismatch, the 3-strike latch and what resets it |
| `PhonePipeStatusTest` | 6 | the link needs only the secret, relay on/off, the "Phone link · …" status lines, the mismatch line, the cooldown line naming its cause, console offered and open |
| `AdapterCycleTest` | 4 | Bluetooth ON after a seen OFF keeps the fresh server; ON without a seen OFF resets it |

Console core and transports (`ble`, 86):

| Suite | Tests | Covers |
| --- | --- | --- |
| `ConsoleCoreTest` | 35 | the transport-neutral console core: lines, captures, cards, auth sniffing, the silence alert (no passphrase hint on the phone link), the held typed command |
| `PhoneLinkTransportTest` | 30 | the v2 console transport: INFO makes it ready (board, firmware, link MTU), COMMAND and BINARY out within credit, TEXT/BLOB/CARD/MIRROR/ABORT in, the P4's CLOSE reasons, the user's CLOSE 0, the open and INFO timeouts, streams begun under another console |
| `ConsoleResendTest`, `ConsoleNoticesTest` | 11, 10 | design A's one-time resend after a renewed session; the firmware's fixed console notices (lockout, session expiry, the new `bledisconnect` reply) |

`PipeGattServer`, `PipeRuntime`, `PhonePipeService`, the console facade's choice between the v2
stream and design A, and the pages need Android. They are covered by review and the hardware runs
above (2026-10-17 for v1, 2026-10-20 for v2). Not yet hardware-qualified (see *Not yet covered*
under the v2 run):
- Remove destination;
- *Keep the link in the background* off, with its 5 min grace, RESET 18 and the boot/update/sticky
  gate;
- the phone's mismatch latch, with its advertising stop and Retry.

The fixtures are the firmware's files, SHA-256-pinned and never hand-edited. Tests use synthetic
destinations and codes only.
