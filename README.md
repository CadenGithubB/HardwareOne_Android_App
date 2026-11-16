# HardwareOne Console (Android) — v2.7.1

A **Google-free** Android app that scans for, connects to, and controls an **ESP32-S3
"HardwareOne"** device over **Bluetooth LE** — a terminal-style console plus purpose-built
pages for device status, sensors, battery, and the on-device LLM. It speaks the device's
plaintext CLI **and, optionally, an app-layer encrypted channel** (X25519 +
ChaCha20-Poly1305) that makes the console link confidential **without any BLE pairing/bonding**.

- **More than a console:** a **Devices** page (scan / connect / battery) and a **Console**,
  plus drill-in pages for **device status**, **performance**, **sensors** (with a live gamepad
  visualizer), **R1 ring health**, **on-device LLM chat** (replies streamed token-by-token), a
  **file browser** (browse / view / upload / manage device files over the encrypted channel),
  **OTA**, **ESP-NOW**, **automations**, **offline maps**, **camera** and **microphone** capture,
  and **device settings**, with device notification cards and a home-screen widget.
- **Closed-loop offline OTA:** choose a signed `.hw1ota` file already on the phone, stage it with a
  checkpointed encrypted binary BLE transfer, and let the device's native ESP-IDF recovery updater
  verify/install it. The app reconnects, observes the firmware health trial, and acknowledges the
  durable result.
- **Optional phone link (the BLE relay pipe; experimental; phone link v2 hardware-tested with a
  HardwareOne P4 on 2026-10-20; an OTA over the link, an overnight soak and phone-client mode
  (`blemode phone-client`) are not yet tested):**
  for a HardwareOne P4, the phone acts as a Bluetooth peripheral and holds one encrypted link with
  it. No Bluetooth pairing: the link has its own app-layer channel (HW1-PIPE-v1, inner protocol v2)
  keyed by a **device code** that HardwareOne makes and shows once (or by a passphrase), which is all
  the link needs. Paired with a device code, the app's **console runs inside the link**, with relay
  forwarding on or off, listed on the Devices page as **HardwareOne (via phone link)**; on a
  passphrase link the console falls back to attaching over the same link in glasses mode
  (`blemode client`, Secure Channel required). With **Relay forwarding** on and one approved
  destination, the link also carries the device's **end-to-end encrypted** relay traffic as opaque
  bytes through your WireGuard tunnel — the app never sees inside the TLS. Off by default.
  HardwareOne needs phone link v2 firmware: older firmware must be flashed first. See
  [docs/BLE_RELAY_PIPE.md](docs/BLE_RELAY_PIPE.md).
- **No Firebase, no Play Services, no analytics, no Nearby/Fast Pair.** Only
  `android.bluetooth.*` plus FOSS libraries (AndroidX, BouncyCastle).
- **Network access only for relay forwarding.** The `INTERNET` permission exists solely for the
  phone link's relay forwarding; nothing else in the app opens a socket, and it connects only to
  the one relay destination you approved, only through the VPN, and only while the switch is on.
- **Security built in:** optional encrypted channel; login credentials encrypted in the
  hardware **Keystore** behind **biometric/PIN**; encrypted on-device **log storage**;
  `FLAG_SECURE` (screenshots/recording blocked).
- Kotlin + Jetpack Compose, single `Activity`, raw `android.bluetooth` GATT. Foldable-aware.
- `minSdk 26` (Android 8.0) → `targetSdk 35` (Android 15). GrapheneOS / AOSP / stock
  Pixel/Samsung.
- Distributable as a plain **APK** via GitHub Releases / Obtainium / F-Droid.

---

## 1. Toolchain (FOSS, no Android Studio)

You only need a JDK, the Android SDK, and the bundled Gradle wrapper. The example uses
Homebrew on macOS; any JDK 17 + the Android command-line tools work the same.

```bash
# A FOSS JDK 17 (Eclipse Temurin — not Google). AGP 8.7 requires JDK 17+.
brew install --cask temurin@17

# The Android SDK, without the IDE.
brew install --cask android-commandlinetools
```

Point the tools at an SDK location and install the pieces this project needs:

```bash
# Where the SDK lives (pick any path you like).
export ANDROID_HOME="$HOME/Library/Android/sdk"
mkdir -p "$ANDROID_HOME"

# Make the CLI tools + this build visible in your shell.
export PATH="$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$PATH"

# Accept licenses (Google SDK terms — required to download platform bits).
yes | sdkmanager --sdk_root="$ANDROID_HOME" --licenses

# Install exactly what the build uses.
sdkmanager --sdk_root="$ANDROID_HOME" \
  "platform-tools" "platforms;android-35" "build-tools;35.0.0"
```

> **The only unavoidable "Google" bit** is the Android SDK itself (platform + build
> tools). It needs no Google account, phones nothing into your build, and puts nothing
> into your APK. F-Droid's build servers use the same SDK. Android Studio is **not**
> required.

Add `export ANDROID_HOME=...` and the `PATH` line to your `~/.zshrc` so future shells
find the SDK. (Alternatively, create a `local.properties` file in this folder with
`sdk.dir=/absolute/path/to/sdk` — but `local.properties` is git-ignored on purpose.)

---

## 2. Build the APK

From this project directory:

```bash
# Debug APK — installable immediately, signed with the auto-generated debug key.
./gradlew assembleDebug
# -> app/build/outputs/apk/debug/app-debug.apk

# Release APK — unsigned until you sign it (see §4).
./gradlew assembleRelease
# -> app/build/outputs/apk/release/app-release-unsigned.apk
```

The first run downloads Gradle 8.13 and the Android Gradle Plugin; subsequent builds are
fast. No Google sign-in, ever.

---

## 3. Install & run

With the device connected over USB (USB debugging on) **or** using any file transfer:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Or just copy the `.apk` to the phone and open it (allow "install unknown apps").

On first launch the app asks for **Nearby devices** (BLUETOOTH_SCAN / BLUETOOTH_CONNECT)
permission. The scan is flagged `neverForLocation`, so **no location permission is
requested on Android 12+**. Starting the phone link also asks, on Android 12+, for **Nearby
devices** (BLUETOOTH_CONNECT / BLUETOOTH_ADVERTISE: the phone advertises to HardwareOne) and, on
Android 13+, for notifications (optional: they show the link's ongoing status, and the tap-to-resume
notice if Android refuses a background restart).

---

## 4. Signing a release (for GitHub / Obtainium / F-Droid)

Create a keystore **once** and keep it safe (never commit it):

```bash
keytool -genkeypair -v -keystore hardwareone-release.jks \
  -keyalg RSA -keysize 4096 -validity 10000 -alias hardwareone
```

Sign and align the release APK with the SDK's `apksigner`/`zipalign`:

```bash
BT="$ANDROID_HOME/build-tools/35.0.0"
"$BT/zipalign" -v -p 4 \
  app/build/outputs/apk/release/app-release-unsigned.apk \
  app-release-aligned.apk
"$BT/apksigner" sign --ks hardwareone-release.jks \
  --out HardwareOne-2.8.0.apk app-release-aligned.apk
"$BT/apksigner" verify --print-certs HardwareOne-2.8.0.apk
```

`HardwareOne-2.8.0.apk` is what you attach to a GitHub Release. For Obtainium, point it
at your GitHub releases page. For F-Droid, the
[reproducible/`fdroiddata`](https://f-droid.org/docs/) workflow uses this same toolchain.

---

## 5. How the app talks to the device

The connection sequence is exactly what the firmware enforces (see
[`LegacyGattTransport.kt`](app/src/main/java/com/hardwareone/console/ble/LegacyGattTransport.kt),
the GATT client that [`BleManager.kt`](app/src/main/java/com/hardwareone/console/ble/BleManager.kt)
drives):

1. `connectGatt(autoConnect = false, TRANSPORT_LE)`; on connect, request **HIGH**
   connection priority.
2. `discoverServices()`.
3. `requestMtu(517)` — the firmware does *not* start MTU negotiation, so the app must.
   The **granted** value (often 247–517) is used as the real per-notification size; the
   app never assumes it got the full 514-byte payload.
4. Enable notifications on **RESPONSE**: `setCharacteristicNotification(true)` **and**
   write `0x0001` to its CCCD (`0x2902`). Skipping the CCCD write = no data.
5. **If a secure-channel passphrase is configured**, run the handshake (below) before
   anything else; otherwise talk plaintext.
6. **Log in** (required by default): send `login <user> <pass>` to **REQUEST**. Success
   replies `Login successful …`; any command before login replies `Authentication required …`.
7. Send any CLI command to **REQUEST**; replies arrive asynchronously as **RESPONSE**
   notifications and stream into the log.

**Over the phone link** (**HardwareOne (via phone link)**) the console does not use this sequence.
Paired with a device code (and with `bleconsole` on), HardwareOne opens the console as a **stream
inside the phone link's own session**: no scan, no GATT client, no Command service and no Secure
Channel handshake, because the link's HW1-PIPE encryption already covers it. The stream's first
record names the board and firmware (shown on the connection card). A command can be up to 511
bytes. Nothing is cut to the MTU: each message HardwareOne sends (a printed line, or a command's
result) arrives whole, up to 4,608 bytes. An OTA frame is at most 489 bytes (a 12-byte header
plus 477 bytes of the update), with at most 8 in flight. The stream starts signed out, and
HardwareOne always requires `login` there. When HardwareOne does not offer the stream (a link keyed
by a passphrase, or by a code typed into `phone secret`), the app falls back to *design A*: in
glasses mode it joins the link as a GATT client of the Command service, with no scan and no
connection-priority request; the MTU comes out at 244 (216-byte commands), the secure channel is
required, service discovery times out after 12 s (the other setup steps after 3 s), and there is
no Device Information service. See
[docs/BLE_RELAY_PIPE.md](docs/BLE_RELAY_PIPE.md#app-console-over-the-pipe-link).

### BLE contract (Command service)

| Role | UUID | Properties |
|------|------|-----------|
| Command service | `12345678-…-cdef0` | — |
| REQUEST | `12345678-…-cde01` | Write / Write-No-Response — commands **or** secure frames |
| RESPONSE | `12345678-…-cde02` | Notify (CCCD `0x2902`) — replies **or** secure frames |
| STATUS | `12345678-…-cde03` | Read (JSON, always plaintext) |

The optional **Data service** (`…-cdef1`) is ignored. Standard **Device Information**
(`0x180A`) is read after a direct connection (firmware/model/manufacturer — logged in the console;
the firmware also appears on the Devices page's connection card). The phone link's console stream
gives the board and firmware in its first record instead, and the design-A attach has none.

### Secure channel (optional app-layer encryption)

The BLE link uses **no pairing/bonding/link-encryption**. Confidentiality is instead
**app-layer** — *HardwareOne Secure Channel v1* — riding the same REQUEST/RESPONSE
characteristics as opaque binary:

- **X25519** key agreement · **HKDF-SHA256** · **ChaCha20-Poly1305** · pre-shared
  passphrase (PBKDF2). Ephemeral keys per connection ⇒ forward secrecy; the passphrase
  authenticates the peer.
- Enable it in **⚙ → Secure channel** with the **same passphrase** set on the device
  (`blesecret <pass>` then `blesecure on`). The app runs the handshake right after
  subscribing — the console shows a **"securing"** phase, then `Secure channel established`.
- `login` and all commands run **inside** the encrypted channel.
- The phone link's console stream does not use it (the link's own channel encrypts it); the
  design-A attach over the phone link requires it, with the same passphrase as HardwareOne's
  `blesecret`.
- Implemented in
  [`SecureChannel.kt`](app/src/main/java/com/hardwareone/console/security/SecureChannel.kt);
  the byte-for-byte wire contract + interop test vectors are in
  [`docs/SECURE_CHANNEL_V1.md`](docs/SECURE_CHANNEL_V1.md). The crypto is unit-tested and
  verified against the firmware's libsodium implementation.

> **Replies & truncation:** in **secure** mode the firmware chunks replies into multiple
> encrypted frames and the app **reassembles** the stream, so long output arrives intact.
> In **plaintext** mode a reply is one notification of up to `MTU − 3` bytes and longer
> output is truncated by the firmware. With more than one client connected the firmware
> encrypts **per-connection** (secure) or prefixes `"[ble conn:<id>] "` (plaintext).
> On the phone link's console stream nothing is cut to the MTU: each message HardwareOne sends (a
> printed line, or a command's result) arrives whole, as one record chain of up to 4,608 bytes.

---

## 6. Using the app

The app opens on the **Devices** page. A header toggle flips between **Devices** and
**Console**; both share the one connection.

### Devices

1. **SCAN** finds devices advertising the Command service UUID (by UUID, not name);
   **RECONNECT** re-opens the last device.
2. Tap a device to connect. The connection card shows each step (discover → MTU →
   subscribe → [securing →] ready) and, once connected, the device's **battery**.
3. **DISCONNECT** drops the link.
4. With the phone link ready, **HardwareOne (via phone link)** (under *Phone link — tap to attach
   the console*) puts the console on the link, whether relay forwarding is on or off. Paired with a
   device code (and with `bleconsole` on), HardwareOne opens the console as a stream inside the
   link: the card goes from securing straight to ready and shows the board's name, *Link: via phone
   link* and *Secure: yes*, the console says *Console open over the phone link*, and the header
   reads *online via phone link as `<user>`*. If HardwareOne does not offer the stream (a passphrase
   link), the app falls back to attaching as a GATT client over the same link (design A), which
   needs glasses mode (`blemode client`), `blesecret` on HardwareOne and the same passphrase in
   **⚙ → Secure channel**. Either way it opens by itself when *Open console when the phone link is
   up* is on (the phone link page; on by default). **DETACH CONSOLE** closes the console only (its
   login ends with it); the phone link stays up, and the console stays closed on that link until you
   tap the entry again. Each new link starts a signed-out console, so you log in again (with
   **Remember**, after the biometric/PIN prompt).
   If the app stays in the background for more than 30 minutes and the console carries no results
   in that time, the app stops asking for the console and HardwareOne closes the stream (the link
   stays up); it reopens, signed out, when you come back. HardwareOne's own idle logout (15 minutes
   by default) signs the console out but keeps it open; the app then offers to log in again.
5. While the console last ran over the phone link and that link is down, **RECONNECT** hides and the
   page says to start (or wait for) the phone link; **SCAN** still makes a direct connection. After
   `openble` on HardwareOne, scan and connect directly as usual; when HardwareOne goes back to
   glasses mode, the link returns and the console moves back to it by itself.

### Phone link (⚙ Settings → Phone link)

- **Pair with a device code** (first-time setup; what the console over the link needs): on
  HardwareOne choose **Bluetooth → Phone → New code and pair** on the OLED, or run `phone pair new`
  on its serial console. It shows a 16-character code once (`XXXX-XXXX-XXXX-XXXX`) and waits 3
  minutes for the phone. On the phone link page type it under **Pair with a device code** (tap
  **PAIR WITH A DEVICE CODE** first when a secret is already set); case, dashes and spaces do not
  matter, and I, L and O count as 1, 1 and 0. The last symbol is a check: the field says *A valid
  device code.* only when it matches, so a mistyped symbol is caught before anything is saved. Tap
  **PAIR**, then **START** if the link is off. The code becomes the link's secret (replacing a
  passphrase), never leaves this phone, and ends the current session.
- **Or a passphrase:** set it on HardwareOne with `phone secret <passphrase>` (serial console, super
  admin, never over Bluetooth) and enter the same text under **Phone link passphrase**. A passphrase
  link carries no console stream: HardwareOne offers the console stream only with a code it made itself (a
  code typed into `phone secret` counts as a passphrase), so the console uses the design-A attach
  (see Devices). A passphrase saved by 2.7.x keeps working this way after the update.
- **START** / **STOP PHONE LINK** run or stop the link; it needs only the secret (the relay
  destination is optional). **STOP PHONE LINK** asks first (*Stop the phone link?*): it ends the app
  console and relay forwarding until you start the link again, so to stop only relay use the
  **Relay forwarding** switch, and the console stays on. The status line reads, for example,
  *Phone link · Ready · relay off*, *… · relay on* or *… · 2 streams* (live relay streams), and the
  **Console stream** row says whether HardwareOne offers the console (*offered by HardwareOne*, or
  *not offered (needs a device code and bleconsole on)*).
- **Relay forwarding** carries the device's relay traffic (Chat and Terminal) through this phone
  when it is away from Wi-Fi, to the destination you approved. Off (or with no destination), its
  relay requests are refused at once so it tries Wi-Fi, and the link and the console stay up.
  Turning it off also ends any live relay stream (a chat in progress over the phone fails); a
  stream that ends is never reconnected or replayed. **REMOVE DESTINATION** (it asks first) deletes
  only the destination and likewise ends live relay streams.
- **Keep the link in the background** (on by default): off, the link runs while the app is open and
  stops 5 minutes after you leave it (not while a relay stream is live; an open console does not
  count); opening the app starts it again. Keep the app open during a firmware update over the
  phone link.
- **FORGET THIS P4** deletes the link secret (device code or passphrase) and the destination on this
  phone and stops the link. Nothing on HardwareOne changes; there, `phone forget` removes the
  pairing.
- **Firmware older than phone link v2 is not supported.** This app speaks only phone link v2 (inner
  protocol version 2). HardwareOne firmware that speaks v1 (what app 2.7.x worked with) must be
  flashed with v2 firmware first; until then neither relay forwarding nor the console runs over the
  link (direct mode, `openble`, still works). The app answers any other version with a version
  signal, and after three attempts in a row it stops advertising: the status reads *Firmware does
  not match this app*, the page says *HardwareOne's firmware does not match this app. Update the
  app (or the firmware), or use direct mode.*, and **RETRY** (or Stop/Start, or Forget) tries
  again. A mismatch never starts the 30 s authentication cooldown. In the other direction, v2
  firmware stops reconnecting to an older app after three attempts and reports *phone app too
  old*.
- **Recovery:** after Bluetooth off/on the phone link comes back on its own: the phone opens one
  fresh GATT server and advertises again, HardwareOne reconnects after 5 s, 15 s, then every 30 s,
  and the console reopens signed out. With *Keep the link in the background* on, the link also
  comes back after Android kills the app (without the app on screen; the console reopens when you
  open the app), after an app update, and after a reboot once the phone is unlocked. For that, set
  battery to **Unrestricted** (**ALLOW BACKGROUND USE**), turn on Always-on VPN for your VPN app (for
  relay forwarding), and leave GrapheneOS's Bluetooth timeout off; **Force stop** turns the link off
  until you open the app. Closing the app from Recents closes the console but leaves the link
  running.

### Console

1. **Log in** — the **LOGIN** button opens a dialog (password masked on screen and in the
   log), or type `login <user> <pass>`. Tick **Remember** to save the credentials
   (biometric/PIN-gated, hardware-Keystore-encrypted) and auto-login next time.
2. Type commands (e.g. `help`, `whoami`) and press **SEND** / the keyboard's send key.
3. The header row packs the controls — the **Devices ▾ / Console ▾** switcher (on the Console,
   **Console ▾** has *Save log* / *Clear log*), the notification bell and **⚙** (Settings) — with the
   status line (*online as `<user>`*, or *online via phone link as `<user>`*) on the second row.

### Devices ▾ — device pages

Once logged in, the **Devices ▾** segment of the header opens the device pages (a page the
firmware build lacks is greyed, with the reason):

- **Status page** — a polled health/connectivity view (firmware, IP, uptime, I²C device
  list, LLM state, …) with a battery card; first load shows a spinner, then refreshes
  silently. See [docs/DEVICE_STATUS.md](docs/DEVICE_STATUS.md).
- **Sensors** — per-sensor cards from `sensors json`, per-sensor settings (`controls json`)
  and documented actions; the gamepad renders a **live graphical visualizer** (joystick +
  buttons), like the web/G2 UI. See [docs/SENSORS_DESIGN.md](docs/SENSORS_DESIGN.md).
- **LLM chat** — on-device LLM over BLE: pick/load a model, send a prompt, and watch the
  reply **stream token-by-token**; **Stop**, **Retry**, and **Clear** (which also resets the
  device-side conversation).
- **Files** — a file browser over BLE: list directories with storage usage, view text files,
  **upload** files from the phone (chunked, base64 over the encrypted console), and create /
  rename / delete (each action gated by the firmware's per-entry permission bits). Requires an
  encrypted console — the **Secure Channel**, or the phone link's console stream, which
  HardwareOne treats as confidential — and an **admin** login. Large media (> 256 KB) is steered
  to the web.
- **OTA update** — imports a local `.hw1ota` bundle through Android's system picker and performs the
  complete signed update over an encrypted console (the **Secure Channel**, or the phone link's
  console stream) with a **superadmin** login. The app does not download releases, open external
  links, join the recovery AP during the normal path, or request storage permission; OTA uses no
  network access. HardwareOne re-verifies the manifest, ESP image signature, digest, board/layout,
  downgrade policy, and power safety. Transfer uses exact-offset binary frames in bursts of up to 20
  frames between device checkpoints (halved under pressure, grown back on progress; at most 8 in
  flight on the phone link's console stream, paced by HardwareOne's credit), per-member
  size/SHA-256 contracts, and partial cleanup on cancellation; the app then reconnects and monitors
  probation. An OTA over the phone link is not yet hardware-tested; with *Keep the link in the
  background* off, keep the app open until it finishes.
- **Sync clock** sets the device clock from the phone (`timeset`); **RECONNECT** is on the
  Devices page.

---

## 7. Foldable / Pixel Fold support

The app is foldable-aware (`androidx.window` + Compose `WindowSizeClass`):

- **Resizes smoothly without recreating** the Activity on fold/unfold (`configChanges` +
  `resizeableActivity`). The typed command and any open dialog survive the transition
  (`rememberSaveable`).
- **Unfolded inner screen / landscape:** content is centred and width-capped (~760dp) so
  log lines and the input field stay readable instead of stretching across the wide,
  near-square display. The folded cover screen uses the normal full-width single column.
- **Tabletop posture** (half-open, laid down like a tiny laptop): the layout splits at the
  hinge — the scrolling **log** sits on the upper, propped-up panel and the **controls +
  input** on the lower, flat panel.

> **Best-effort flag:** the tabletop split keys off the hinge *thickness* and the
> centred-hinge assumption of the Pixel Fold, not pixel-exact hinge coordinates, so it is
> robust but not surveyed to the millimetre. Vertical-hinge "book" posture is detected but
> intentionally rendered like the normal centred layout in v1. Both are easy to extend in
> [`FoldPosture.kt`](app/src/main/java/com/hardwareone/console/ui/FoldPosture.kt) /
> [`ConsoleScreen.kt`](app/src/main/java/com/hardwareone/console/ui/ConsoleScreen.kt).

## 8. Project layout

```
app/src/main/
├── AndroidManifest.xml          BLE perms (neverForLocation), FLAG_SECURE, pipe service and its perms
├── java/com/hardwareone/console/
│   ├── MainActivity.kt          single Activity; permissions, BT-enable, biometric, nav
│   ├── RemovedFeatureCleanup.kt deletes data left by the removed Home AI bridge on upgrade
│   ├── ble/
│   │   ├── BleConstants.kt       UUIDs + limits
│   │   ├── ConnectionState.kt    connection phases + DeviceInfo / DiscoveredDevice / Capture
│   │   ├── BleManager.kt         console facade: one console at a time (direct, design-A attach or phone link stream); CONSOLE_WANTED
│   │   ├── ConsoleCore.kt        transport-neutral console: line assembly, cards, captures, auth sniffing, watchdog
│   │   ├── ConsoleTransport.kt   the seam between the core and a transport
│   │   ├── LegacyGattTransport.kt GATT client: direct path (`openble`) and the design-A attach; secure-channel framing
│   │   ├── PhoneLinkTransport.kt console stream inside the phone link session (v2 records)
│   │   ├── ConsoleNotices.kt     device notice parser (lockout, session expiry, session ended, …)
│   │   ├── ConsoleResend.kt      rules for resending a command after a renewed console session (design-A attach)
│   │   ├── DeviceCapabilities.kt `features json` model (greys pages a build lacks)
│   │   ├── DeviceNotification.kt device notification cards
│   │   ├── DeviceStatus.kt       `status json` model (connectivity, LLM, …)
│   │   ├── PerfModels.kt         Perf page models (CPU, stacks, memory)
│   │   ├── I2cDevice.kt          `devices json` model
│   │   ├── SensorSnapshot.kt     `sensors json` model
│   │   ├── SensorControls.kt     `controls json` model
│   │   ├── BatteryInfo.kt        `batterystatus json` model
│   │   ├── HealthModels.kt       `ring health json` model (R1 ring)
│   │   ├── LlmModels.kt          LLM status / result / chat-message models
│   │   ├── FileModels.kt         file-browser models (listing/stats/read/write + perms)
│   │   ├── OtaModels.kt          OTA bundle, binary frame contract and status models
│   │   ├── EspNowModels.kt       ESP-NOW `… json` replies
│   │   ├── Automation.kt         `automationlist json` model
│   │   ├── MapModels.kt          Maps page models (map, waypoints, GPS, tracks)
│   │   ├── HwMapFile.kt          `.hwmap` v6 vector map parser
│   │   └── MediaModels.kt        camera + microphone models
│   ├── pipe/                     phone link / BLE relay pipe: one encrypted link to a P4 carrying relay streams (BLE → opaque TCP → VPN → relay; TLS end to end) and the console stream
│   │   ├── PipeWire.kt           v2 wire values: UUIDs, opcodes (+ LINK_STATE), errors 1–18, flags, slots, limits (V/P), version signal, byte ring
│   │   ├── PipeSecureChannel.kt  HW1-PIPE-v1 initiator (X25519/HKDF/ChaCha20-Poly1305, unsigned counters)
│   │   ├── PipeSecret.kt         device code (normalise, check symbol) + passphrase entry rules (as `phone secret`) + PBKDF2 PSK
│   │   ├── PipeSession.kt        pure bounded protocol + stream state owner (phone role): 3 class slots, flags, LINK_STATE
│   │   ├── PipeTarget.kt         OPEN destinations; canonical URL → target matching the firmware
│   │   ├── PipeEngine.kt         one session: handshake, one notification outstanding, teardown, relay sockets, console stream, flag changes
│   │   ├── DispatchingConnector.kt routes an OPEN by address type: relay (1–3) to TCP, console (4) to its endpoint
│   │   ├── ConsoleEndpoint.kt    the phone's end of a console stream (in memory, never a socket; credit, events)
│   │   ├── ConsoleRecords.kt     console record codec (INFO/TEXT/BLOB/CARD/MIRROR/ABORT in, COMMAND/BINARY out)
│   │   ├── PipeNetwork.kt        VPN-network DNS + one bound TCP connect
│   │   ├── VpnNetworkTracker.kt  the WireGuard VPN network: availability, DNS servers, routes
│   │   ├── PipeGattServer.kt     GATT server instances, CCCD admission, advertising, retirement
│   │   ├── AdapterCycle.kt       Bluetooth OFF → ON: exactly one GATT server after a restart
│   │   ├── PipeAttPolicy.kt      ATT request decision table (no bonding, plain permissions)
│   │   ├── PipeCooldown.kt       global 30 s authentication cooldown
│   │   ├── PipeVersionLatch.kt   3-strike version-mismatch latch (firmware-009 §5.4)
│   │   ├── PipeConfig.kt         optional relay destination record (+ migration of the bonded-design record)
│   │   ├── PipeStore.kt          link secret (code or passphrase) + destination (separate Keystore keys), enabled / relay / background / secret-is-code flags
│   │   ├── PipeLog.kt            qualification log (JSON lines keyed by corr and stream id; no endpoints or content)
│   │   ├── PhonePipe.kt          process-wide status, wording + intents; the console link and stream; CONSOLE_WANTED; app visibility
│   │   ├── PipeLinkGate.kt       per-session gate for the link the console uses (publish/clear)
│   │   └── PhonePipeService.kt   foreground service, boot/update receiver, runtime (PSK, VPN, flags, wake lock)
│   ├── security/
│   │   ├── SecureChannel.kt      X25519/HKDF/ChaCha20-Poly1305 handshake (BouncyCastle)
│   │   ├── CredentialStore.kt    login password — auth-gated AES-GCM Keystore
│   │   ├── SecretBox.kt          channel passphrase — non-auth AES-GCM Keystore (at rest)
│   │   └── LogVault.kt           encrypted log files (RSA-wrapped AES-GCM; biometric to read)
│   ├── ui/
│   │   ├── ConsoleViewModel.kt   flows → pages; captures, command echo, masking, store facades
│   │   ├── UiCommon.kt           page toggle + shared buttons / spinner / battery glyph / status
│   │   ├── DevicesScreen.kt      device selection page (scan, connect, battery; phone link console entry, detach)
│   │   ├── ConsoleScreen.kt      Compose console (responsive + tabletop)
│   │   ├── NotificationsUi.kt    notification cards
│   │   ├── StatusScreen.kt       polled device-status page (+ battery card)
│   │   ├── PerfScreen.kt         Perf page
│   │   ├── SensorsScreen.kt      per-sensor cards, settings, documented actions
│   │   ├── SensorVisualizers.kt  live gamepad (joystick / buttons) visualizer
│   │   ├── SensorActions.kt      per-sensor documented-action registry
│   │   ├── HealthScreen.kt       R1 ring health
│   │   ├── LlmChatScreen.kt      on-device LLM chat (streamed replies, load/stop/retry/clear)
│   │   ├── FilesScreen.kt        BLE file browser (browse/view/upload/manage + picker)
│   │   ├── OtaScreen.kt          offline OTA
│   │   ├── EspNowScreen.kt       ESP-NOW (+ EspNowConfigScreen.kt / EspNowDeviceScreen.kt / EspNowBondScreen.kt)
│   │   ├── AutomationsScreen.kt  automations
│   │   ├── MapsScreen.kt         offline maps (+ MapCanvas.kt: native .hwmap renderer)
│   │   ├── CameraScreen.kt       camera capture to file + saved-file browser
│   │   ├── MicScreen.kt          microphone capture to file + saved-file browser
│   │   ├── DeviceSettingsScreen.kt device settings editors (+ ControlWidgets.kt)
│   │   ├── SettingsScreen.kt     appearance · phone link entry · credentials · logs · secure channel
│   │   ├── PhonePipeScreen.kt    phone link: start/stop (with confirm), relay forwarding, console, device-code pairing / passphrase + destination, background, diagnostics, qualification log
│   │   ├── SavedLogsScreen.kt    encrypted saved-log list (+ storage info)
│   │   ├── LogViewerScreen.kt    decrypted viewer + plaintext export
│   │   ├── FoldPosture.kt        Jetpack WindowManager → fold posture
│   │   ├── ThemePreference.kt    theme persistence
│   │   └── theme/Theme.kt        light/dark "glassmorphism" Material3 theme
│   └── widget/
│       ├── HardwareOneWidgetProvider.kt  home/lock-screen widget (connection dot, device name, chosen fields)
│       └── WidgetConfigActivity.kt       per-widget field choice
└── res/  (+ res/values-night/)  adaptive icon, strings, day/night window themes
app/src/test/                     1318 JVM tests (`./gradlew testDebugUnitTest`)
├── …/ble/                       console core, phone link transport, notices, resend, models (148)
├── …/pipe/                      wire, session, engine (relay, console, link flags), exhaustion, targets, secret + device code, latch, gate, adapter cycle; firmware fixtures X1–X3 (v1), X1 v2, X2 v2, X4 (console records + codes), v2 handshake golden (1163)
├── …/security/                  SecureChannel unit tests + interop vectors (7)
└── resources/pipe/              the firmware's fixture files (v1 and v2)
docs/BLE_RELAY_PIPE.md            phone link v2 / BLE relay pipe: contract, pairing, console stream, setup, recovery, qualification
docs/SECURE_CHANNEL_V1.md         the secure-channel wire contract (app ↔ firmware)
docs/DEVICE_STATUS.md             status-page data contract
docs/SENSORS_DESIGN.md            sensors-page design + per-sensor actions
docs/AGENT_PROMPT_AFTER_P4_ERASE.md  prompt: re-pair and re-verify the app after a P4 erase-flash
```

---

## 9. Security & privacy notes

- **Confidentiality:** the console link can be **app-layer encrypted** (Secure Channel v1 — X25519
  + ChaCha20-Poly1305; see §5), using **no BLE pairing/bonding** — so the console creates no
  OS-level bonds to manage or leak. (The optional phone link creates no bond either: its link is
  protected by its own app-layer channel, HW1-PIPE-v1, keyed by a separate secret: a device code
  HardwareOne makes, or a passphrase. The console stream inside it is always encrypted by that
  channel.) Without a Secure Channel passphrase the direct console link is plaintext (the device's
  default). `login` is required either way (authorization), on top of encryption
  (confidentiality). If cleartext ever appears on a link that should be encrypted, the app
  **flags it and drops it** rather than displaying it.
- **Credentials at rest:** a saved login password is encrypted with a **hardware Keystore**
  key (StrongBox/TEE) gated by **biometric/PIN**; the channel passphrase uses a non-auth
  Keystore key (encrypted at rest, read automatically at connect), and the phone link's secret
  (device code or passphrase) and relay destination each use their own non-auth Keystore key, so
  the link can come back while the phone is locked (after its first unlock). Passwords are **masked**
  in the on-screen log, and the password field uses a no-suggestions keyboard.
- **Saved logs** are encrypted on device (Keystore envelope; biometric/PIN to open) in
  app-private storage. Plaintext only leaves via an explicit **Export**.
- **`FLAG_SECURE`** (always on, not user-toggleable): blocks screenshots, screen recording,
  screen-share, and the recents preview.
- **Network:** the `INTERNET` permission is used only by the phone link's optional relay
  forwarding, to open one TCP socket per device stream to the single approved destination, bound to
  the VPN network; it never falls back to cellular, forwards opaque TLS bytes and cannot read them.
  Off by default, and refused at once while the Relay forwarding switch is off. See
  [docs/BLE_RELAY_PIPE.md](docs/BLE_RELAY_PIPE.md).
- `allowBackup="false"`; no third-party analytics/SDKs (only FOSS AndroidX + BouncyCastle). What
  you build is what runs.

---

## License

[GNU GPLv3](LICENSE). You may use, study, share, and modify this software; derivative
works must remain under the GPLv3.
