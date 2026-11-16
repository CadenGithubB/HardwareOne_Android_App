# Prompt for the Android app agent — reconfigure the app after a P4 erase-flash

Paste everything below the line.

---

You are working in `~/esp/hardwareone-android-app`, the HardwareOne Console
Android app (Kotlin + Compose, v2.7.1, applicationId `com.hardwareone.console`). The working
tree is dirty on `main`: it carries the console-on-pipe-link attach work that was
hardware-tested on 2026-10-19 and is deliberately not committed. Do not commit anything.

## Situation

The paired HardwareOne **ESP32-P4X-EYE** was `erase-flash`ed and reflashed from scratch with
the `p4-full-debug` saved configuration (phone pipe + camera + glasses + ring + local STT +
HTTP LLM source + microSD, every debug flag on at boot). Everything the device held is gone:
NVS, LittleFS, user accounts, the Wi-Fi list, the BLE Secure Channel passphrase, the phone
link secret, and the relay/LLM settings. The device has been through the first-boot setup
wizard again, so it has a fresh super-admin account and a **new phone link device code**.

The device's BLE and Wi-Fi MACs come from the onboard ESP32-C6 radio companion, whose own
flash was not touched, so the device's Bluetooth address is unchanged. The phone, however,
still holds state that refers to the *old* device image:

- the old phone link secret (device code) in `PipeStore`,
- possibly saved console login credentials in the Keystore for the old account,
- possibly a Secure Channel passphrase that no longer matches the device,
- the approved relay destination (this one is probably still correct — it describes the relay,
  not the device).

## Your job

Get the app talking to the reflashed device again, over **both** paths, and verify it:

1. the **phone link** (the app is the BLE peripheral; `pipe/*`, `ui/PhonePipeScreen.kt`),
2. the **app console inside that link** (console stream slot 2, `ble/PhoneLinkTransport.kt`),
   listed on the Devices page as *HardwareOne (via phone link)*.

## Ground rules for this run

- **Do not drive the phone UI over adb.** Give the user short numbered steps naming the exact
  button labels, then ask what the screen shows. Use adb only to observe
  (`adb logcat`, `dumpsys`, prefs) and for things the user cannot easily do, like a process
  kill — and warn before one.
- Device-side commands must be given to the user to run **on the P4's USB serial console**
  (or its screen). `phone pair new`, `phone secret`, `blesecret`, `blesecure` and
  `blerequireauth` are super-admin and are refused over Bluetooth. Note that opening the P4
  serial port with DTR low before RTS resets the board — tell the user to use a monitor with
  OS-default DTR/RTS (`idf.py monitor`, `screen`); a serial login survives closing the port.
- Nothing is "working" until it is proven on the hardware. No commits, and do not offer one.
- If you need to rebuild the app: `export JAVA_HOME=/opt/homebrew/opt/openjdk@17;
  export PATH=$JAVA_HOME/bin:$PATH` first, or `./gradlew` prints "Unable to locate a Java
  Runtime" and still exits 0. `lintDebug` has 4 pre-existing errors that are not yours.
  Check first whether the APK on the phone already matches this tree
  (`adb shell dumpsys package com.hardwareone.console | grep versionName` — expect `2.7.1`;
  confirm with the user whether the installed build is the 2026-10-19 console-on-pipe-link
  build before reinstalling anything).

## The sequence to walk the user through

Read `docs/BLE_RELAY_PIPE.md` §Setup and §"App console over the pipe link" before you start;
it is the contract, and the firmware wins any disagreement.

1. **Re-pair the phone link with the device's new code.** On the P4, as super admin on serial:
   `phone pair new` — it prints a 16-symbol code once (`XXXX-XXXX-XXXX-XXXX`), stores it as the
   phone secret, restarts the link and keeps pairing open for 3 minutes. If that window lapses,
   `phone pair` opens a fresh 60 s one.
   In the app: ⚙ Settings → **Phone link** → *Phone link setup* → **PAIR WITH A DEVICE CODE**,
   type the code (case, dashes and spaces are ignored; I/L/O read as 1/1/0), **PAIR** enables
   only once the check symbol passes. Then **START** on the Phone link card, granting Nearby
   devices if asked. You do **not** need FORGET THIS P4 first — pairing replaces the secret —
   but the app will refuse the old secret silently if you skip the re-pair, so this step is
   mandatory.
2. **Confirm the link comes up.** The page should walk *Waiting for HardwareOne* →
   *Authenticating* → *Secure channel up* → *Ready (phone side)* → *Ready*. On the P4,
   `phone status` should read `pipe=ready … paired=yes auto=on`. Ask the user to read the
   page's **Console stream** row: with a code the device made itself and `bleconsole on`
   (the default), it must say the device offers the console. If it does not, the device fell
   back to design A and the console needs `blesecret` on both sides instead — flag that rather
   than working around it.
3. **Console login.** Every new link needs a fresh `login`; there are no resume tickets. If the
   user recreated the same username/password in the setup wizard, the Keystore credentials and
   auto-login still work. If the account name or password changed, have them use ⚙ Settings →
   **Security** → **Forget saved credentials**, then log in on the console with *Remember*
   ticked. Verify a couple of commands (`whoami`, `blestatus`, `phone status`) return over the
   link.
4. **Secure channel.** The device's `blesecret` is gone, so the app's Secure Channel setting
   (⚙ Settings → Security → *Secure channel*) is now out of step with it. Decide with the user:
   either set the same passphrase on the device (`blesecret <phrase>`, and `blesecure on` if
   they want plaintext refused) and keep it in the app, or **Disable** it in the app. It is not
   needed for the v2 console stream — only for the direct `openble`/`openconsole` path and for
   design A.
5. **Relay forwarding (only if the user wants it).** The stored destination should still be
   right; have them check *Relay destination* on the page against the device's `llmhttpurl`,
   re-approve it if it differs, and turn **Relay forwarding** on. Then confirm, on the page,
   *VPN covering this app* = yes, and on the P4 `relay status` shows a request taking the phone
   path. Remember RELAY_ON is 1 only with the switch on, a destination stored and the VPN up.
6. **Recovery behaviour.** Confirm *Keep the link in the background* and *Open console when the
   phone link is up* are still on (they are per-app settings and survived), and re-check the
   one-time Android setup the doc's §"Lifecycle and recovery" lists (battery **Unrestricted**,
   notifications allowed) if the app was reinstalled.

## Report back

What state each of the six steps reached, read from the app page, the console and
`adb logcat -s PhonePipe:* PipeEngine:* BleManager:*` (adjust the tags to what the code
actually uses). Call out anything that behaved differently from `docs/BLE_RELAY_PIPE.md` — a
divergence is a bug to report, not something to paper over. Say plainly which of the untested
gaps you did or did not touch (H5 OTA over the console stream, H7 overnight soak, H9
phone-client mode are known-unrun).
