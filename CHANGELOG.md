# Changelog

All notable changes to this project are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com) and this project uses
[Semantic Versioning](https://semver.org).

## [3.0.0] — 2026-11-28

The app now works with HardwareOne firmware 1.0 only, and can run its console over the phone link.

### Upgrade notes
- **Requires firmware 1.0.** This version does not work with firmware 0.99.x, and firmware 1.0
  does not work with 2.7.1 or earlier: the phone link's inner session and many command names
  changed. Keep 2.7.1 for a device that stays on 0.99.x. Update the app and the firmware together.
- **Firmware 1.0 is a full-erase install.** User accounts, the Bluetooth secret (`blesecret`), the
  phone link secret, ESP-NOW pairings and saved settings are gone after the upgrade. Create the
  accounts again, then set up the phone link and pair the app again. Until then the app's stored
  phone link secret, Secure Channel passphrase and saved login are stale: enter them again.
- **New phone link pairing.** On the device, sign in as a super admin on its serial console or
  OLED and run `phone pair new`. It shows a 16-symbol code once and keeps pairing open for
  3 minutes; type the code on the app's BLE relay pipe page. A code gives both the relay and the
  app console; the console also needs `bleconsole on` on the device. A passphrase set with
  `phone secret <passphrase>` still works, but carries the relay only; then run `openphone` and
  `phone pair` on the device while the phone is advertising.
- **ESP-NOW:** every device in a mesh must run firmware 1.0 (the mesh format changed), and they
  must be paired again after the erase.
- **The direct connection needs `openconsole` on the device.** Firmware 1.0 offers the scannable
  console only in its console server role, which `openconsole` starts (it closes the glasses, ring
  and phone link). A device in normal use offers its console over the phone link instead.
- Saved automations that call a renamed command (see Changed) fail on the device until edited.
- **Needs the firmware with request ids, the new console Bluetooth ids, the versioned Secure
  Channel and the versioned phone link channel** (console service `b7e10100-…`, HELLO version
  byte 1 on both the console's Secure Channel and the phone link's HW1-PIPE-v1, `reply_lost`).
  Against an earlier 1.0 snapshot the app finds no device (other service id), and both handshakes
  are refused as another version; there is no fallback.
- **Update packages** must carry `signature.keyId` and the data-schema range of the current
  `tools/ota/make_manifest.py`; older `.hw1ota` files are refused by the app and the device.

### Added
- **Console over the phone link.** When the phone link is up and the device offers its console,
  the Devices page shows **HardwareOne (via phone link)**: tap it to run the console, every device
  page and OTA over the link, with no direct connection and no Secure Channel passphrase (the link
  is already encrypted). The link page has **Open the console when the phone link is up** (on by
  default); **DETACH CONSOLE** on the Devices page lets the console go while the link and relay
  stay up. A direct connection and the link console are never active at the same time. The widget's
  tap reconnects over the link when it offers the console.
- **Relay switch.** The link page has a **Relay** switch separate from Start/Stop. With it off the
  link (and the console) stays up and HardwareOne stops routing through the phone; its status reads
  "relay off in the app". The relay destination is now optional: the link starts with a secret
  alone, and the relay stays off until a destination is approved.
- **Pairing code entry.** The secret field accepts the device's 16-symbol code in any spelling
  (dashes, spaces and case do not matter; I and L read as 1, O as 0), checks its check symbol as
  you type and says when a code has a typo. The page shows whether a pairing code or a passphrase
  is stored, never the value. It also shows the console's state and explains why the device does
  not offer it (passphrase, or `bleconsole` off).
- **Request ids and verdicts.** Every command the app sends — page reads, checked commands, lines
  typed in the console, login, OTA checkpoints, commands forwarded to ESP-NOW peers — goes out as
  `@<id> <command>` and is answered by exactly one `@<id> ok|err <code> <len>` reply (with
  `@<id> out …` messages for what it printed), on both links. A reply reaches the request that
  asked for it and nothing else; every request has a timeout. The device's verdict and code
  replace reading the reply text: `denied` raises the role notice, `unknown_command` greys out the
  verb, `auth_required` signs out, `busy` (the command did not run) is retried once,
  `bad_request` (a usage error) shows its reason, `reply_lost` (the command ran but its reply could
  not be delivered) is never retried and is shown as "the command ran but its reply was lost",
  `auth_failed` / `locked_out` feed the login dialog, and any other login refusal (the account
  store could not be read, the connection changed during the login) is shown with the device's
  own reason, never as a wrong password. The console shows the same output as before, without the
  header; a printed line the device split across two plaintext notifications is shown whole.
- **Reply format check.** After sign-in the app reads `versions json` once; when the device's
  `console_reply_format` is not the one the app reads (1), it says to update the app or the
  firmware.
- **Device refusals are shown with their reason.** A failed command's reply body carries the
  device's reason (`Error: …`, `Usage: …`, `Unknown command: …`). The app ends the wait at once and
  shows it on the page, instead of waiting out a timeout and showing "No response".
- **Admin and super-admin notices.** A command refused for the signed-in account's role raises a
  banner ("Needs an admin", "Needs a super admin", "View-only account"). The status line shows
  "(admin)" after an admin's name.
- **Login lockout and session expiry.** A wrong password, the device's login lockout (with its
  countdown; LOG IN and auto-login wait until it ends) and the device's idle session expiry are
  each shown in the login dialog, which reopens after an expiry.
- **ESP-NOW:** **Revoke device** (unpair and refuse it until `espnowunrevoke`); a **Start ESP-NOW**
  button when it is stopped, and a hint when no device name is set; **Make role automatic** and the
  bond's agreement, role source and forwarding state on the Bond page, now labelled experimental.
- Device settings: names for the modules firmware 1.0 added (radio companion, clock, LED matrix,
  G2 glasses, speech to text, quick note and others).

### Changed
- **Renamed device commands** the app now sends: `ring health json` (was `healthstatus json`),
  `automation run` / `automation trigger` (were `automationrun` / `automationtrigger`),
  `fmradiomute off` (was `fmradiounmute`), `devicename` (was `espnowsetname`; 1–31 letters,
  digits and `-`, and it is also the Bluetooth name and Wi-Fi hostname), `espnowunpair` /
  `espnowrevoke` (replace `espnowforget`), and `notifyusermute set <kind> on` (the old form
  replaced the whole mute list). Help text names the firmware's `phone …` and `relay status`
  commands instead of the removed `phonepipesecret` / `phonepipe …`.
- **Settings panels send the right command.** Each row of a sensor or device settings panel is
  set with its own `cmd` from `controls json`, not its JSON key, which named a different command
  or none for many settings (whole modules failed to save, and the LLM temperature ran the
  chip-temperature command). A row without a command is shown read-only. Decimal values are
  always sent with a dot, whatever the phone's language.
- **ESP-NOW peers have three states** (online / connecting / offline). Remote commands are
  forwarded exactly as typed (the app no longer appends `json`, which firmware 1.0 peers reject)
  and end in one result row: the output, or Busy, Refused, No answer or No result; a result that
  arrives after that is shown as late. Sent messages show "busy, send again" and "refused" instead
  of "sending…" forever, and a refused send says why. Peer file fetches complete on the device's
  own result and refuse a file over the transfer limit up front. Metadata edits show the peer's
  reply. A non-admin account is told that messages and remote results need an admin, instead of
  an empty chat. **Unpair** now asks first, needs a super admin and is the full teardown (it also
  ends a bond with that device). The per-device badge now reads "Encryption: on/off".
- **"Enabled" now reads "Start at boot"** where firmware 1.0 changed its meaning (ESP-NOW and MQTT
  on the Status page, ESP-NOW mode). Running state is shown separately; the Automations switch is
  "Scheduler running".
- Start/stop/open/close commands (camera, microphone, GPS, LLM, health logging, bond) treat the
  device's "already running" / "not running" answer as done.
- LLM chat reads the firmware's model list (`llmmodels json` schema 2), loads a model by its id
  and greys out unavailable ones.
- R1 Health finds the newest health log on the device instead of assuming one path, and explains
  when a log is sealed by capture encryption and cannot be read over Bluetooth.
- Live GPS tracking uses the device's own `gpstrack live start|stop`.
- The RTC buttons are labelled by direction ("RTC → system clock", "System clock → RTC"); the old
  labels were reversed.
- The Status page shows flash storage as "unavailable" when the device has no reading, instead of
  0 KB.
- An empty scan explains `openconsole` and the phone link route, and the connection card says
  whether the console is direct or on the phone link.
- `login` quotes a user name or password that contains a space, and commands are capped at the
  device's 511 bytes, the `@<id> ` request prefix included (on the direct secure link also at
  one frame, MTU − 28).
- **Console Bluetooth ids.** The direct console's service and characteristics moved to
  HardwareOne's private base: service `b7e10100-6f7d-4b2e-a8c4-3d9f5021c6a0`, request
  `b7e10101-…`, response `b7e10102-…`, status `b7e10103-…`. The app scans for the new service.
- **Secure Channel version byte.** HELLO and HELLO_ACK carry the channel version (1); a device of
  another version answers REJECT 0x04, shown as "the app and firmware speak different console
  channel versions; update" instead of a wrong passphrase. A longer REJECT or HELLO_ACK is read by
  its known bytes; an unknown REJECT reason is a generic failure, and REJECT 0x03 (renewed session)
  says to connect again.
- **Phone link channel version byte.** The phone link's outer channel (HW1-PIPE-v1) HELLO and
  HELLO_ACK carry a version byte (1; 50 bytes, a minimum). HardwareOne refuses another version
  with REJECT `05 04 <version>` before any key or pairing check; the app shows "The app and
  HardwareOne speak different phone link channel versions: update the app or the firmware", never
  a failed pairing, and starts no authentication cooldown. A HELLO_ACK of another version (or one
  too short to carry it) is read the same way. Diagnostics name the end reasons as the device
  does (`protocol`, `version`, `paused`, …).
- **The plaintext "Secure channel required" refusal** is now the framed answer to its own request
  (`err secure_channel_required`); the app no longer applies the unframed line to every request
  in flight.
- **`fileread … bin` bodies** (map downloads, media) travel with their own request: a Secure
  Channel binary message or a BLOB chain starting `@<id> out <len>`, before the `fileread` reply.
  The phone link console no longer pairs a BLOB with the TEXT after it.
- **Update packages (`.hw1ota`):** the manifest's signature names its key (`keyId`, the first 16
  hex digits of SHA-256 over the public key), which must be the bundled key's; unknown envelope
  keys are ignored. The signed payload's data schema is now a range (`minDataSchema`..
  `maxDataSchema`, checked well formed here and against the device's stored-data schema by the
  device), `minReaderVersion` above 1 is refused as "needs a newer app", and the reserved bytes
  are ignored. The OTA page shows the signing key id and the schema range.

### Fixed
- A device that lacks a command is recognised from its `unknown_command` reply to that very
  command (a forwarded command whose peer lacks a verb no longer marks a local tool unavailable),
  so the tool is marked unavailable instead of being asked again.
- Peer file fetches no longer always end in "timed out" (the fetch was sent without `json` but its
  reply read as JSON), and the waypoint list is read again (its header carries the firmware's
  `OK: ` stamp).
- **The phone link uses much less battery while idle.** With the link up and nothing moving, the
  app woke the phone 20 times a second and rebuilt its status about 4 times a second. It now checks
  once a second while idle, and reports its status only when something changed. An open console
  alone no longer keeps the phone awake: device output arrives over Bluetooth anyway, so the app
  holds the phone awake only for 30 seconds after it sends something (a command or an update
  chunk). Before, a device that logs kept the phone awake all night.
- **The widget shows the device as connected while the phone link is up**, even with the app
  closed. It read offline a few minutes after the app closed, though the link kept running.

### Removed
- The reply-attribution heuristics the request ids made unnecessary: serialising every request
  for attribution by order, the failure-line grace timer, counting typed commands ahead of a
  capture, claiming a capture's reply by a leading `{`, and the raw-body/header pairing of
  `fileread … bin`.
- **Setting the OTA recovery password from the app.** Firmware 1.0 refuses `otapin` over
  Bluetooth; set it on the device's USB serial console. The OTA page says so when it is missing.
- Reading the reply text to tell a lost reply from a `busy` one: the device now says
  `reply_lost`.
- **"Forget crypto identity"** on the ESP-NOW device page (`espnowforget` no longer exists; Unpair
  now removes the identity), and the unused plain `espnowpair` path.
- Support for firmware 0.99.x and the previous phone link session (two streams, no flags), with
  its test fixtures. A device still on the old session is refused, and a device on a newer one is
  told the app is too old.

### Security
- **Debug logging no longer records ESP-NOW peer credentials.** The capture debug log wrote the
  first 40 characters of every captured command to the system log, which for `espnowremote` and
  `espnowfetch` included the peer's user name and password. Those commands (and `login`) are now
  logged by their verb only.
- Signed-in state follows the framed result of the app's own `login` / `logout` (and
  `auth_required`), plus the device's unsolicited `[ble] Session expired` line matched at the start
  of a line. Printed output, the console mirror and cards never move it.
- Lines typed in the console are debug-logged by their verb only (they can carry a passphrase or
  a Wi-Fi key).
- The phone link page never shows the stored secret, only its kind, and the link's console is
  confidential to the device without a Secure Channel passphrase.

## [2.7.1] — 2026-10-17

Code cleanup: the Home AI bridge is removed, now that the BLE relay pipe does its job.

### Removed
- **Home AI bridge.** The hotspot-based bridge added in 2.7.0 is gone: its Settings entry and page,
  its Devices-page status line, its foreground service and its tests. The BLE relay pipe reaches the
  same home relay over Bluetooth, needs no hotspot, and keeps TLS end to end between the device and
  the relay instead of terminating it on the phone. A device that was set up for the bridge still
  has `llmhttpurl` and `llmhttpca` pointing at the phone; set them back to your relay's, then use
  the pipe (see `docs/BLE_RELAY_PIPE.md`).
- **Leftover bridge data is deleted** on the first launch after the update: its settings, its
  private CA key and that key's Keystore entry, and its notification channel.
- **BouncyCastle PKIX dependency.** It was only used to issue the bridge's certificates; the app
  now ships only BouncyCastle's core crypto provider.

### Security
- **Smaller network surface.** The app no longer listens on any port, and the `INTERNET`
  permission is now used only by the BLE relay pipe's VPN-bound outgoing connections.

## [2.7.0] — 2026-10-17

HardwareOne can now reach its AI away from Wi-Fi through the phone, over Bluetooth or the phone's
hotspot, and the app gains device notifications and offline OTA.

### Added
- **BLE relay pipe (optional, experimental).** A HardwareOne P4 away from Wi-Fi can reach its
  existing HTTPS relay through the phone.
  - **How it works:** the phone is a Bluetooth peripheral and forwards the device's TLS bytes,
    unopened, over an ordinary socket through the WireGuard tunnel. TLS stays end to end between the
    device and the relay, so the phone never sees the request, the token or the reply.
  - **Security:** there is no pairing or bond. The Bluetooth hop runs inside its own HW1-PIPE-v1
    channel (X25519, ChaCha20-Poly1305), keyed by a dedicated pipe passphrase entered with the same
    rules as the device's `phonepipesecret`.
  - **Limits:** one session at a time, a 30 s cooldown after a failed authentication, and bounded
    buffers with credit flow control. A failed stream is never reconnected or replayed. VPN loss
    keeps the pipe ready and refuses new streams.
  - **Recovery:** an enabled pipe comes back by itself after Bluetooth off/on, a reboot (once
    unlocked), an app update or a crash. After a background stop by Android, it comes back on the
    next app open.
  - **Tested on hardware** with a HardwareOne P4 in both of its Bluetooth client modes, through the
    VPN on Wi-Fi and on mobile data. See `docs/BLE_RELAY_PIPE.md` for the results and the remaining
    gaps.
  - **Its page** under ⚙ Settings has Start/Stop, the passphrase and destination, background-setup
    hints, endpoint-free diagnostics and an exportable qualification log.
- **Home AI bridge (optional).** Away from home, HardwareOne can keep using the AI on the home
  machine: the device joins the phone's hotspot and sends its HTTPS requests to the app, which
  forwards them to the home relay through the WireGuard tunnel (the WireGuard app stays the only
  VPN; the bridge never routes outside it). It works independently of the Bluetooth console, so the
  device can stay in glasses mode. The page under ⚙ Settings has explicit Start/Stop, separate
  hotspot-listener and home-relay status with actionable messages (no hotspot, no VPN, route
  missing, unreachable, certificate untrusted/mismatch, token rejected), a relay probe that sends
  no prompt, and the exact `llmhttpurl`/`llmhttpca` lines to apply on the device (copy, or push the
  URL over Bluetooth). Runs as a foreground service with a visible notification for locked-screen
  use; follows hotspot address changes and reissues its certificate automatically. Forwards only
  `POST /v1/chat/completions` and `POST /v1/terminal` with the relay's own size/time limits, and
  never retries: an uncertain outcome is reported as such. See `docs/HOME_AI_BRIDGE.md`.
- The bridge page checks that the phone can actually answer hotspot clients. A non-bypassable
  VPN with `AllowedIPs 0.0.0.0/0` makes Android route those replies into the tunnel, so the device
  times out while the listener looks healthy; the page now flags the listener as unreachable and
  names the hotspot prefix to exclude in WireGuard and the home prefixes to keep. VPN lockdown
  (replies refused outright) is reported separately.
- While the home relay is silent after its headers (the agent is still thinking), the bridge sends
  the device one SSE comment line every 20 s. The firmware ignores comment lines but resets its
  60 s stall timer on any byte, so a slow first token no longer ends the turn; the relay may now
  stay silent for up to the 300 s turn limit.
- **The app is now a device notification sink.** HardwareOne's notification system already fans an
  event out to the OLED banner, the web toast and the G2 lens; the app joins as a fourth surface
  (firmware sink `NSINK_APP`, master switch `notifydeviceapp`). Cards arrive unsolicited on the
  existing command link as one `#NOTIF {json}` line, and appear as a banner over whatever page is
  showing plus a list behind a new header bell. Per-kind muting (`notifyusermute`) and the personal
  importance floor (`notifylevel`) are wired to the same device-side prefs the other surfaces use.
- Notification cards are session-scoped: the device only sends them to a logged-in session and
  filters them for that user, so the app drops its list on logout or disconnect. Every card is also
  mirrored into the console log, since the device drops rather than queues cards when the link is
  busy and the console is the durable record.
- **Closed-loop offline OTA over Bluetooth.** The Devices menu now includes an OTA page that imports
  a local `.hw1ota` release bundle, validates its structure/signature/image identity on the phone,
  stages the signed image and manifest through a dedicated encrypted binary BLE protocol, asks HardwareOne's native
  ESP-IDF recovery updater to verify and install it, reconnects after reboot, monitors the 60-second
  health probation, and acknowledges the durable result.
- **Checkpointed bulk transfer.** OTA sends three exact-offset binary frames per burst, then reads the
  device's authoritative offset before continuing. Candidate and manifest each declare an exact size
  and SHA-256 digest, and cancellation asks the device to delete the active partial.
- **Recovery fallback credential setup.** A missing recovery WPA2/HTTP password can be sent once over
  encrypted BLE; it is never written to app storage or command history.

### Changed
- The relay pipe writes connection-state, MTU, subscription and advertising events to the system log
  under the tag `PipeGatt`. It names devices `dev1`, `dev2`, … and never logs a Bluetooth address.
- The app now declares `BLUETOOTH_ADVERTISE` (Nearby devices, Android 12+) for the BLE relay pipe,
  plus the normal `RECEIVE_BOOT_COMPLETED` and `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` so an enabled
  pipe can restart after a reboot or update and its page can offer battery "Unrestricted". The pipe
  also uses the existing network/foreground-service permissions below.
- The app now declares `INTERNET`, `ACCESS_NETWORK_STATE`, `CHANGE_NETWORK_STATE` (normal, used only
  as the Android 14 foreground-service prerequisite), `FOREGROUND_SERVICE(_CONNECTED_DEVICE)`,
  `POST_NOTIFICATIONS` and `WAKE_LOCK` for the Home AI bridge (the BLE relay pipe uses them too).
  Only the bridge and the pipe open sockets; both are off until configured and started.

### Security
- The relay pipe never terminates TLS, parses HTTP or stores payloads. It creates no Bluetooth
  bond: every frame on the link is authenticated and encrypted with HW1-PIPE-v1 keys derived from
  the pipe passphrase, which never leaves the phone, and failed authentication starts a 30 s
  cooldown. It connects only to the approved destination (checked before any DNS or TCP), resolves
  and connects only through the VPN network, keeps the passphrase and destination encrypted under
  separate non-exportable Keystore keys, and logs no endpoint or content.
- OTA adds no network or broad storage permission. The system document picker supplies the local
  bundle, OTA uses no network access, and the device independently verifies its embedded release
  trust root before selecting the image.
- The bridge terminates the device's TLS with an app-owned ECDSA CA whose private key is stored
  with a non-exportable Keystore key, pins the home leg to the imported relay CA with hostname/IP
  verification, binds every outbound socket to the VPN network (no process-wide binding, no
  fallback), passes the device token through without storing it, and logs no token or
  conversation text.
- Every OTA control/data step requires the HardwareOne Secure Channel and a live superadmin session;
  the protocol exposes no caller-selected device path.

## [2.6.3] — 2026-07-13

A failed secure connection now explains itself on the Devices page.

### Fixed
- **Clear error when a device has no passphrase.** Connecting to a device that has no secure
  passphrase set — while the app is configured to require one — no longer silently stops on the
  Devices page. A "Secure connection failed" dialog now explains why and what to do (set a
  passphrase on the device with `blesecret`, or clear it in the app to connect in plaintext). The
  same dialog also covers a wrong passphrase and a handshake timeout; previously the reason
  appeared only in the console.

## [2.6.2] — 2026-07-12

Bigger Bluetooth uploads, and long transfers no longer die when the screen sleeps.

### Changed
- **Bluetooth file uploads are no longer capped at 256 KB.** An upload is now allowed as long as it
  fits in the device's free storage, matching the web uploader. Large files still transfer slowly
  over Bluetooth — the device's web page is much faster for big files.
- **The screen stays awake during a file transfer.** While a file is uploading or downloading over
  Bluetooth (map downloads included), the screen no longer times out — previously it could sleep,
  background the app, and drop the transfer. Normal screen timeout resumes the moment it finishes,
  and this now applies on every screen rather than only the map view.

## [2.6.1] — 2026-07-11

Streamlines the offline-map viewer's on-screen controls and fixes a stale status line.

### Changed
- **On-map controls reworked.** Feature search and GPS now live in two matching icon buttons at the
  top of the map, and the separate Search panel is gone. Panning, zooming, and rotating are
  gesture-only (drag, pinch, two-finger twist); the live zoom and angle chips tap to reset to 1× / 0°.
  The old +/− / rotate / recenter buttons were removed.
- **Selected feature is labelled.** Choosing a search result now shows its name with an ✕ to clear the
  selection — the name, the segment cycler, and the map pin all clear together.

### Added
- **GPS updates toggle and rate.** The satellite button turns position polling over Bluetooth on and
  off (dark when off, yellow while acquiring, green once fixed). A new "GPS updates" setting picks the
  poll rate (2 / 5 / 10 / 30 s); both persist across launches.

### Fixed
- **Stale "No reply."** Loading a map that was already downloaded on the phone no longer shows a
  spurious "No reply." above the rendered map.

## [2.6.0] — 2026-07-11

Offline maps: view, search, and navigate the device's map on the phone — no internet, no Google.

### Added
- **Offline map viewer.** Downloads the device's loaded `.hwmap` vector map over the Secure Channel
  and renders it natively on the phone (roads, water, parks, buildings, rail/bus/ferry, land) — fully
  offline, no online tiles or Google services. Touch-first: drag to pan, pinch to zoom, two-finger
  rotate, with the OLED map mode's follow-GPS behavior.
- **Layers, search, and transit.** Per-type layer toggles, feature-name search with result cycling,
  and a list of the map's named transit routes — tap any to locate it.
- **Waypoints.** Add (including long-press-to-drop), rename, note, set as nav target, import/export,
  and clear — synced to the device over the same CLI.
- **GPS & tracks.** Live position with a location context bar ("On <road> • Near <area>"), live track
  recording, device track-log listing/loading, multi-file stitching, and export.
- **Map management.** Download/save, upload `.hwmap` files to the device, load/unload, and organize
  `/maps/`.

### Notes
- Rendering scales to large maps (tens of thousands of features): merged, decimated per-style
  geometry when zoomed out, switching to per-feature detail past ~5×, so panning stays smooth at
  every zoom. BLE map uploads cap at 256 KB — use the device's web page for larger maps.

## [2.5.1] — 2026-06-28

First version of a home- and lock-screen status widget.

### Added
- **Status widget (home & lock screen).** A glanceable, non-sensitive widget showing a connection
  status dot, the device name, and per-widget-configurable fields (battery %, voltage, firmware
  version, last-updated time) picked in a config screen when the widget is added. Resizable, and fits
  a single 1×1 cell.
- **Tap to reconnect.** Tapping the widget opens the app and reconnects to the last device (its
  address is persisted, so it works after a cold start). From the lock screen it prompts unlock first.

### Notes
- A widget can't drive Bluetooth, so it renders the last-known snapshot the app pushed. When that
  snapshot is stale it confirms the dot against the OS's current Bluetooth connection state (a local
  query, no scanning), so a closed app reads "offline" rather than a frozen "connected". Live data
  (battery/voltage) refreshes while the app is open or on tap; the app-closed self-refresh is bounded
  by Android's 30-minute widget tick.

## [2.5.0] — 2026-06-22

ESP-NOW messaging reliability overhaul, plus full-width tool pages on large/unfolded displays.

### Fixed
- **Non-chat records no longer leak into the conversation.** Command results, metadata, and boot
  notices are classified by record type, so they stay out of the message feed — and the fix survives
  an app reload.
- **Reliable message paging.** The BLE reply-capture layer now waits for a complete response instead
  of flushing a partial one, eliminating truncated pages, cross-talk between concurrent requests, and
  the inconsistent message counts seen when re-opening a peer.
- **The message feed no longer wedges** — re-opening a device reliably restarts its poll loop.
- **Metadata sync no longer races the chat feed** (it loads on demand from the Info tab instead).

### Added
- **Scroll back through the full message history**, with auto-scroll only when pinned to the bottom.
- **Pretty-printed JSON** for remote-command results.
- **Clear failure reasons** surfaced for peer file fetches (e.g. file-too-big) instead of a silent timeout.
- **Automation cadence** (daily / weekly / …) shown in trigger summaries.

### Changed
- **Device tool pages fill the full width** on unfolded / large-screen displays, matching the console page.
