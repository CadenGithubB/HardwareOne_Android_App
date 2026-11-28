# HardwareOne Console (Android) — v3.0.0

A **Google-free** Android app that scans for, connects to, and controls an **ESP32-S3
"HardwareOne"** device over **Bluetooth LE** — a terminal-style console plus purpose-built
pages for device status, sensors, battery, and the on-device LLM. It speaks the device's
plaintext CLI **and, optionally, an app-layer encrypted channel** (X25519 +
ChaCha20-Poly1305) that makes the console link confidential **without any BLE pairing/bonding**.

> **Firmware:** the code in this repository needs HardwareOne firmware **1.0** and does not work
> with 0.99.x firmware; for a device that stays on 0.99.x, use the 2.7.1 release. The firmware 1.0
> support has not been tested on hardware yet. See the `[Unreleased]` upgrade notes in
> [CHANGELOG.md](CHANGELOG.md) (firmware 1.0 is a full-erase install, so the phone link is paired
> again).

- **Two ways to connect:** directly, to a device running its console server (`openconsole`), or
  over the **phone link**, the encrypted link a device in normal use keeps to the phone, which
  carries the console beside the relay.
- **More than a console:** a **Devices** page (scan / connect / battery) and a **Console**,
  plus drill-in pages for **device status**, **sensors** (with a live gamepad visualizer),
  **battery**, **on-device LLM chat** (replies streamed token-by-token), and a **file
  browser** (browse / view / upload / manage device files over the encrypted channel).
- **Closed-loop offline OTA:** choose a signed `.hw1ota` file already on the phone, stage it with a
  checkpointed encrypted binary BLE transfer, and let the device's native ESP-IDF recovery updater
  verify/install it. The app reconnects, observes the firmware health trial, and acknowledges the
  durable result.
- **Optional phone link / BLE relay pipe (experimental):** for a HardwareOne P4, the phone acts as
  a Bluetooth peripheral and carries the device's **end-to-end encrypted** relay traffic as opaque
  bytes through your WireGuard tunnel — the app never sees inside the TLS — and, when the device
  offers it, the app console. No Bluetooth pairing or bond: the link has its own app-layer channel
  (HW1-PIPE-v1) keyed by the link secret, either the 16-symbol pairing code from the device's
  `phone pair new` (relay and console) or a passphrase from `phone secret` (relay only). One
  approved relay destination, and a relay switch separate from the link. Off by default. The
  firmware 1.0 version of the link has not been tested on hardware yet (the earlier version was);
  see [docs/BLE_RELAY_PIPE.md](docs/BLE_RELAY_PIPE.md).
- **No Firebase, no Play Services, no analytics, no Nearby/Fast Pair.** Only
  `android.bluetooth.*` plus FOSS libraries (AndroidX, BouncyCastle).
- **Network access only for the relay.** The `INTERNET` permission exists solely for the BLE relay
  pipe; nothing else in the app opens a socket, and the pipe connects only to the one relay
  destination you approved, only through the VPN. The console over the phone link uses no network.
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
requested on Android 12+**.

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
  --out HardwareOne-1.3.1.apk app-release-aligned.apk
"$BT/apksigner" verify --print-certs HardwareOne-1.3.1.apk
```

`HardwareOne-1.3.1.apk` is what you attach to a GitHub Release. For Obtainium, point it
at your GitHub releases page. For F-Droid, the
[reproducible/`fdroiddata`](https://f-droid.org/docs/) workflow uses this same toolchain.

---

## 5. How the app talks to the device

The console runs on one of two Bluetooth links at a time
([`BleManager.kt`](app/src/main/java/com/hardwareone/console/ble/BleManager.kt)); everything above
the link (the request layer, captures, sign-in tracking, notification cards, OTA frames) is shared
([`ConsoleCore.kt`](app/src/main/java/com/hardwareone/console/ble/ConsoleCore.kt)):

- **Direct:** the app is the GATT client of the device's Command service, below. Firmware 1.0
  offers it only in its console server role: run `openconsole` on the device (it closes the
  glasses, ring and phone link; `closeconsole` sets the client role back and `openble` then brings
  the client stack up again).
- **Phone link:** the device connects to the phone (the app is the GATT server) and runs the
  console as one stream of the phone link, inside its HW1-PIPE-v1 encryption. The device offers it
  only with a pairing code from `phone pair new` and `bleconsole on`. Commands, replies and the
  login are the same as below; the stream carries them as records (see
  [docs/BLE_RELAY_PIPE.md](docs/BLE_RELAY_PIPE.md#app-console-stream)). It needs no Secure
  Channel passphrase, and the STATUS characteristic does not exist on it.

The direct connection sequence is exactly what the firmware enforces:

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
6. **Every command is a framed request** (`BLE_ConsoleReply.h`; the same on both links):
   the app writes `@<id> <command line>` (`<id>` = 1–8 lowercase hex digits, one space; the
   prefix counts toward the device's 511-byte line) and the device answers it with exactly one
   message `@<id> ok <len>\n<body>` or `@<id> err <code> <len>\n<body>`, optionally preceded by
   `@<id> out <len>\n<lines>` messages with what the command printed. `ok`/`err` is the
   executor's verdict; `<code>` is one of `failed`, `bad_request` (a usage error), `unknown_command`,
   `denied`, `auth_required`, `auth_failed`, `locked_out`, `busy` (not run), `reply_lost` (it ran,
   its reply could not be delivered), `secure_channel_required`; the form is
   `console_reply_format` 1 in `versions`, which the app checks once after sign-in. The app
   takes a message as a reply only when the header parses, the id is outstanding and `<len>`
   matches; every request has a timeout. Page requests go out one at a time, lines typed in the
   console at once; the console shows their output and reply bodies without the header.
   Unsolicited messages (`#NOTIF` cards, the `outble` mirror, `[ble] Session expired …`) carry no
   header; the plaintext refusal of a device that requires the Secure Channel is framed
   (`err secure_channel_required`). In plaintext mode the device splits `out` batches to fit one
   notification and answers a reply that does not fit with `err reply_lost`, never a cut one.
7. **Log in** (required by default): `login <user> <pass>` (a value with a space goes in double
   quotes; the tokenizer has no escapes). It answers `ok [ble] Login successful. User: <u>`
   (with ` (admin)` for an admin), `err auth_failed [ble] Authentication failed.`,
   `err locked_out [ble] Login locked out. Retry in N seconds.`, or `err failed` with the
   device's reason when it could not check it (its account store) or the connection changed
   during the login; any command before login `err auth_required`; an idle session ends with
   the unsolicited `[ble] Session expired …` (matched at the start of a line). The app shows
   the failure, lockout and expiry in the login dialog (no login is attempted while a lockout
   runs).
8. A failed command's body is the device's text — `Error: …`, `Usage: …`,
   `Unknown command: <verb>` (JSON commands: `"ok":false` / `"success":false`). The app shows
   that reason; `denied` (`Error: Admin access required …`) raises a role notice; an unknown
   command greys out that verb; `busy` (not run) is retried once for a page request; `reply_lost`
   is never retried and is shown as "the command ran but its reply was lost" (a polled read just
   asks again on its next poll).

### BLE contract (Command service)

| Role | UUID | Properties |
|------|------|-----------|
| Command service | `b7e10100-6f7d-4b2e-a8c4-3d9f5021c6a0` | — (the app scans for it) |
| REQUEST | `b7e10101-…` | Write / Write-No-Response — request lines **or** secure frames |
| RESPONSE | `b7e10102-…` | Notify (CCCD `0x2902`) — replies **or** secure frames |
| STATUS | `b7e10103-…` | Read (JSON, always plaintext) |

HardwareOne's ids share the private base `b7e1XXXX-6f7d-4b2e-a8c4-3d9f5021c6a0` (before
firmware 1.0 the console was `12345678-…-cdef0`). Firmware 1.0 has no data service (`blestream`
and `bleevent` are gone). Standard **Device Information**
(`0x180A`) is read after connecting (firmware/model/manufacturer — shown on the Devices page's
connection card; on the phone link the firmware and model come from the stream's INFO record).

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
- On the phone link the console is already encrypted by the link, so this setting is not used
  there.
- HELLO and HELLO_ACK carry the channel version (1). A device of another version refuses the
  HELLO with REJECT 0x04, which the app shows as "the app and firmware speak different console
  channel versions; update" — never as a wrong passphrase.
- Implemented in
  [`SecureChannel.kt`](app/src/main/java/com/hardwareone/console/security/SecureChannel.kt);
  the byte-for-byte wire contract + interop test vectors are in
  [`docs/SECURE_CHANNEL_V1.md`](docs/SECURE_CHANNEL_V1.md). The crypto is unit-tested against
  the firmware's own vector file (`SecureChannelFixtureTest`).

> **Replies & truncation:** in **secure** mode the firmware chunks replies into multiple
> encrypted frames and the app **reassembles** the stream, so long output arrives intact.
> In **plaintext** mode a reply is one notification of up to `MTU − 3` bytes and longer
> output is truncated by the firmware; its `<len>` then does not match, so the app shows what
> arrived and the request runs into its timeout. With more than one client connected the firmware
> encrypts **per-connection** (secure) or prefixes `"[ble conn:<id>] "` (plaintext).

---

## 6. Using the app

The app opens on the **Devices** page. A header toggle flips between **Devices** and
**Console**; both share the one connection.

### Devices

1. **SCAN** finds devices advertising the Command service UUID (by UUID, not name);
   **RECONNECT** re-opens the last device. The device only advertises it while its app
   console runs: start it on the device with `openconsole` (`bleautostart on` keeps it on at
   boot). `openble` alone does not start the console server. An empty scan says so.
2. Tap a device to connect. The connection card shows each step (discover → MTU →
   subscribe → [securing →] ready) and, once connected, the device's **battery**, and whether
   the link is direct or the phone link.
3. **DISCONNECT** drops the link.
4. **HardwareOne (via phone link)** appears while the phone link is up: tap it to run the console
   over the link (a direct connection is ended first; SCAN or a direct connect lets the link's
   console go again). If the device does not offer its console, the card says why. With
   **Open the console when the phone link is up** on (the phone link page, on by default) this
   happens by itself. **DETACH CONSOLE** lets the console go; the link and its relay stay up.
   RECONNECT and the widget's tap use the link when it offers the console.

### Phone link (⚙ → BLE relay pipe)

1. On the device, as a super admin on its serial console or OLED, run `phone pair new`. It shows a
   16-symbol code once and keeps pairing open for 3 minutes. For the console over the link, also
   run `bleconsole on`. (Alternative, relay only: `phone secret <passphrase>`, then `openphone` and
   `phone pair` while the phone advertises.)
2. On the phone, enter the code (dashes, spaces and case do not matter) or the passphrase, and for
   the relay the device's AI base URL as the one approved destination. Tap **Start**.
3. The **Relay** switch turns the relay on and off without stopping the link. The page also shows
   the console's state, background-operation hints and endpoint-free diagnostics. On the device,
   `phone status` and `relay status` show its side. Details in
   [docs/BLE_RELAY_PIPE.md](docs/BLE_RELAY_PIPE.md).

### Console

1. **Log in** — the **LOGIN** button opens a dialog (password masked on screen and in the
   log), or type `login <user> <pass>`. Tick **Remember** to save the credentials
   (biometric/PIN-gated, hardware-Keystore-encrypted) and auto-login next time. On the phone
   link each console stream starts signed out, and auto-login runs on every reopen.
2. Type commands (e.g. `help`, `whoami`) and press **SEND** / the keyboard's send key.
3. The header row packs the controls — the page switcher (**Devices ▾**, which names the current
   page, and **Console ▾** with *Save log* / *Clear log*), the notification bell and **⚙**
   (Settings) — with the status line (online as `<user>`, plus `(admin)` for an admin, secure
   y/n) on the second row.
4. A command the device refuses shows the device's reason on the page that sent it. A refusal for
   the account's role raises a banner ("Needs an admin", "Needs a super admin", "View-only
   account"); sign in with such an account to do it.

### Devices ▾ — drill-in pages

When logged in, **Devices ▾** opens the device tools:

- **Status page** — a polled health/connectivity view (firmware, IP, uptime, I²C device
  list, LLM state, …) with a battery card; first load shows a spinner, then refreshes
  silently. ESP-NOW and MQTT show "Start at boot" beside their live state. See
  [docs/DEVICE_STATUS.md](docs/DEVICE_STATUS.md).
- **Sensors** — per-sensor cards from `sensors json`, per-sensor settings (`controls json`;
  each row is set with its own `cmd`, and a row without one is read-only) and documented
  actions; the gamepad renders a **live graphical visualizer** (joystick + buttons), like the
  web/G2 UI. Opening and closing sensors needs an admin on firmware 1.0. See
  [docs/SENSORS_DESIGN.md](docs/SENSORS_DESIGN.md).
- **LLM chat** — on-device LLM over BLE: pick/load a model (from `llmmodels json` schema 2,
  loaded by its `id`; unavailable models are listed greyed out), send a prompt, and watch the
  reply **stream token-by-token**; **Stop**, **Retry**, and **Clear** (which also resets the
  device-side conversation).
- **Files** — a file browser over BLE: list directories with storage usage, view text files,
  **upload** files from the phone (chunked, base64 over the secure channel), and create /
  rename / delete (each action gated by the firmware's per-entry permission bits). Requires
  the **Secure Channel** (or the phone link) and an **admin** login. Large media (> 256 KB) is
  steered to the web.
- **OTA update** — imports a local `.hw1ota` bundle through Android's system picker and performs the
  complete signed update over the **Secure Channel** or the phone link with a **superadmin** login. The app does not
  download releases, open external links, join the recovery AP during the normal path, or request
  storage permission; OTA uses no network access. HardwareOne re-verifies the manifest, ESP image signature, digest,
  board/layout, downgrade policy, and power safety. Transfer uses exact-offset binary frames in
  three-frame bursts with device checkpoints, per-member size/SHA-256 contracts, and partial cleanup
  on cancellation; the app then reconnects and monitors probation. The recovery fallback
  password (`otapin`) is set on the USB serial console only; the device refuses it over Bluetooth,
  so the app no longer offers to set it.
- **R1 Health** — the ring's status (`ring health json`), health logging on/off, and the newest
  health log found on the device. A log sealed by capture encryption cannot be read over
  Bluetooth; the page says how to export a readable copy.
- **ESP-NOW** — paired devices and the mesh (peers online / connecting / offline), per-device chat,
  remote commands (sent exactly as typed, ending in one result: the output, or Busy, Refused, No
  answer or No result), the peer's files, its metadata, and **Unpair** / **Revoke** (super admin;
  Unpair removes everything the gateway stored about the device). Messages and remote results need
  an admin login. Every device in a mesh must run firmware 1.0. The bond page is experimental.
- **Automations** (run, trigger, enable, the scheduler switch), **Maps**, **Camera**,
  **Microphone** and **Device settings** (each row set with the command `controls json` names for
  it).
- **Sync clock** sets the device's time from the phone.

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
│   │   ├── BleManager.kt         the console's link (direct GATT client or phone link); secure-channel framing
│   │   ├── ConsoleCore.kt        link-independent console: request ids/timeouts, captures, sign-in tracking, cards, watchdog
│   │   ├── ConsoleReply.kt       `@<id> ok|err|out <len>` header parsing and err codes (BLE_ConsoleReply.h)
│   │   ├── CommandReply.kt       reply body rules: failure reasons, role refusals, session notices, tokens
│   │   ├── PhoneLinkConsole.kt   the console on the phone link's console stream
│   │   ├── DeviceStatus.kt       `status json` model (connectivity, LLM, …)
│   │   ├── I2cDevice.kt          `devices json` model
│   │   ├── SensorSnapshot.kt     `sensors json` model
│   │   ├── SensorControls.kt     `controls json` model
│   │   ├── BatteryInfo.kt        `batterystatus json` model
│   │   ├── LlmModels.kt          LLM status / result / chat-message models
│   │   └── FileModels.kt         file-browser models (listing/stats/read/write + perms)
│   ├── pipe/                     phone link: relay pipe (P4 → BLE → opaque TCP → VPN → relay; TLS end to end) + console stream
│   │   ├── PipeWire.kt           UUIDs, opcodes, flags, errors, limits (V/P), little-endian helpers, byte ring
│   │   ├── PipeSecureChannel.kt  HW1-PIPE-v1 initiator (X25519/HKDF/ChaCha20-Poly1305, unsigned counters)
│   │   ├── PipeSecret.kt         link secret entry rules (pairing code or `phone secret` passphrase) + PBKDF2 PSK
│   │   ├── PipePairCode.kt       the device's 16-symbol pairing code (check symbol, canonical form)
│   │   ├── PipeSession.kt        pure bounded protocol + stream state owner (phone role; 2 relay slots + console)
│   │   ├── PipeRecords.kt        console stream records (INFO/TEXT/BLOB/CARD/…, COMMAND/BINARY)
│   │   ├── PipeConsole.kt        the console stream endpoint (state, events, queued commands)
│   │   ├── PipeTarget.kt         OPEN destinations; canonical URL → target matching the firmware
│   │   ├── PipeEngine.kt         one session: handshake, one notification outstanding, teardown, stream sockets
│   │   ├── PipeNetwork.kt        VPN-network DNS + one bound TCP connect
│   │   ├── VpnNetworkTracker.kt  the WireGuard VPN network: availability, DNS servers, routes
│   │   ├── PipeGattServer.kt     GATT server instances, CCCD admission, advertising, retirement
│   │   ├── PipeAttPolicy.kt      ATT request decision table (no bonding, plain permissions)
│   │   ├── PipeCooldown.kt       global 30 s authentication cooldown
│   │   ├── PipeConfig.kt         approved destination record (+ migration of the bonded-design record)
│   │   ├── PipeStore.kt          link secret + destination (separate Keystore keys), enabled, relay, console auto-attach
│   │   ├── PhonePipe.kt          process-wide status, wording + intents
│   │   └── PhonePipeService.kt   foreground service, boot/update receiver, runtime (PSK, VPN, wake lock)
│   ├── security/
│   │   ├── SecureChannel.kt      X25519/HKDF/ChaCha20-Poly1305 handshake (BouncyCastle)
│   │   ├── CredentialStore.kt    login password — auth-gated AES-GCM Keystore
│   │   ├── SecretBox.kt          channel passphrase — non-auth AES-GCM Keystore (at rest)
│   │   └── LogVault.kt           encrypted log files (RSA-wrapped AES-GCM; biometric to read)
│   └── ui/
│       ├── ConsoleViewModel.kt   flows → pages; captures, command echo, masking, store facades
│       ├── UiCommon.kt           page toggle + shared buttons / spinner / battery glyph / status
│       ├── DevicesScreen.kt      selection page (scan, connect, battery, phone link console)
│       ├── ConsoleScreen.kt      Compose console (responsive + tabletop; Console/Device menus)
│       ├── StatusScreen.kt       polled device-status page (+ battery card)
│       ├── SensorsScreen.kt      per-sensor cards, settings, documented actions
│       ├── SensorVisualizers.kt  live gamepad (joystick / buttons) visualizer
│       ├── SensorActions.kt      per-sensor documented-action registry
│       ├── LlmChatScreen.kt      on-device LLM chat (streamed replies, load/stop/retry/clear)
│       ├── FilesScreen.kt        BLE file browser (browse/view/upload/manage + picker)
│       ├── SettingsScreen.kt     appearance · pipe entry · credentials · logs · secure channel
│       ├── PhonePipeScreen.kt    phone link: start/stop, relay switch, console, secret + destination, background, diagnostics
│       ├── SavedLogsScreen.kt    encrypted saved-log list (+ storage info)
│       ├── LogViewerScreen.kt    decrypted viewer + plaintext export
│       ├── FoldPosture.kt        Jetpack WindowManager → fold posture
│       ├── ThemePreference.kt    theme persistence
│       └── theme/Theme.kt        light/dark "glassmorphism" Material3 theme
├── res/  (+ res/values-night/)  adaptive icon, strings, day/night window themes
└── test/ …/security/            SecureChannel unit tests + interop vectors
    …/ble/                        reply rules, phone link console, settings commands, status / ESP-NOW / LLM / health models
    …/pipe/                       pipe wire/stream/flow, console, pairing code, engine + routes, targets; firmware v2 fixtures
docs/BLE_RELAY_PIPE.md            phone link / BLE relay pipe: contract, console stream, setup, recovery, qualification
docs/SECURE_CHANNEL_V1.md         the secure-channel wire contract (app ↔ firmware)
docs/DEVICE_STATUS.md             status-page data contract
docs/SENSORS_DESIGN.md            sensors-page design + per-sensor actions
```

---

## 9. Security & privacy notes

- **Confidentiality:** the console link can be **app-layer encrypted** (Secure Channel v1 — X25519
  + ChaCha20-Poly1305; see §5), using **no BLE pairing/bonding** — so the console creates no
  OS-level bonds to manage or leak. (The optional phone link creates no bond either: it is
  protected by its own app-layer channel, HW1-PIPE-v1, keyed by a separate link secret, a pairing
  code or a passphrase, and the console it carries is encrypted by that channel. The app never
  shows the stored secret, only its kind.)
  Without a passphrase the link is plaintext (the device's
  default). `login` is required either way (authorization), on top of encryption
  (confidentiality). If cleartext ever appears on a link that should be encrypted, the app
  **flags it and drops it** rather than displaying it.
- **Credentials at rest:** a saved login password is encrypted with a **hardware Keystore**
  key (StrongBox/TEE) gated by **biometric/PIN**; the channel passphrase uses a non-auth
  Keystore key (encrypted at rest, read automatically at connect). Passwords are **masked**
  in the on-screen log, and the password field uses a no-suggestions keyboard. Debug logging
  names credential-carrying commands (`login`, the ESP-NOW relay commands) by their verb only.
- **Saved logs** are encrypted on device (Keystore envelope; biometric/PIN to open) in
  app-private storage. Plaintext only leaves via an explicit **Export**.
- **`FLAG_SECURE`** (always on, not user-toggleable): blocks screenshots, screen recording,
  screen-share, and the recents preview.
- **Network:** the `INTERNET` permission is used only by the optional BLE relay pipe, to open one
  TCP socket per device stream to the single approved destination, bound to the VPN network; it
  never falls back to cellular, forwards opaque TLS bytes and cannot read them. Off by default. See
  [docs/BLE_RELAY_PIPE.md](docs/BLE_RELAY_PIPE.md).
- `allowBackup="false"`; no third-party analytics/SDKs (only FOSS AndroidX + BouncyCastle). What
  you build is what runs.

---

## License

[GNU GPLv3](LICENSE). You may use, study, share, and modify this software; derivative
works must remain under the GPLv3.
