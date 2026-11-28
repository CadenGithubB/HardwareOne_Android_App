# HardwareOne Secure Channel v1 — app-side contract

What the **Android app (initiator)** sends and expects, so the firmware (responder) can
be built to match exactly. App-layer encryption over the existing GATT — **no BLE
pairing/bonding/link-encryption** (that approach is abandoned; it created unremovable
bonds on GrapheneOS). The app side below is implemented and unit-test-verified
(`SecureChannel.kt`); the test vectors in §10 come from that implementation.

> **Status: verified working end-to-end on hardware.** Handshake → login → commands →
> full decrypted output, interoperating with the firmware's libsodium implementation
> (which reproduces §10's vectors exactly). One early issue — the firmware notifying path A
> (debug/broadcast output) as plaintext while secured — was caught by the app and fixed
> firmware-side (encrypt at the `sendBLEResponse()` chokepoint, per §9).
>
> **Firmware 1.0 (current):** HELLO and HELLO_ACK carry a **channel version byte** (§5), the
> console's GATT ids moved to HardwareOne's private base (§1), and every command line inside
> the channel is a framed request `@<id> <line>` answered by `@<id> ok|err …` (§7). The key
> schedule, CONFIRM, CONFIRM_ACK, DATA and the reply-fragment header are unchanged. The app
> checks itself against the firmware's own vectors
> (`tools/ble_secure/fixtures/secure_channel_v1_vectors.json`, copied into
> `app/src/test/resources/secure/`, `SecureChannelFixtureTest`); not yet re-run on hardware.
> It applies to the **direct** console connection only, which 1.0 offers in its console server
> role (`openconsole`). The console over the phone link does not use this channel: it is
> encrypted by the link's own HW1-PIPE-v1 channel (see `BLE_RELAY_PIPE.md`).

## 1. GATT layer
- Command (console) service **`b7e10100-6f7d-4b2e-a8c4-3d9f5021c6a0`** (HardwareOne's private
  base `b7e1XXXX-…`; it was `12345678-…-cdef0` before 1.0): **REQUEST** (`b7e10101-…`, write)
  app→device, **RESPONSE** (`b7e10102-…`, notify + CCCD `0x2902`) device→app, **STATUS**
  (`b7e10103-…`, read), Device Info `180A`. The app scans for the command service id. (Firmware
  1.0 removed the old data service and its `blestream` / `bleevent` streams.)
- Connect sequence unchanged: `connectGatt(autoConnect=false, TRANSPORT_LE)` →
  `discoverServices()` → `requestMtu(517)` → enable RESPONSE notifications (write
  `0x0001` to CCCD).
- **The device must NOT require link-layer encryption / bonding on any characteristic.**
  All security is app-layer, below, riding on REQUEST/RESPONSE as opaque binary messages.

## 2. Two modes
- **Plaintext** (app has no passphrase set): exactly today's behavior — UTF-8 command
  lines on REQUEST, UTF-8 replies on RESPONSE, `login`, etc.
- **Secure** (app has a passphrase set): the app runs the handshake (below) immediately
  after enabling notifications and **before login**; thereafter every REQUEST write and
  RESPONSE notification is a binary secure-channel message.
- v1 assumes **both sides are configured consistently** (operator sets the same passphrase
  on device via `blesecret` and in the app). The app does not auto-probe device mode; on a
  mismatch the handshake simply fails and the app reports it. In secure mode the **first
  REQUEST write will be `HELLO` (0x01)** — the device should expect that.

## 3. Message framing
- Each REQUEST write / RESPONSE notification = one message = `type(1) ‖ payload` (binary).
- Keep each ≤ `negotiated_MTU − 3`. Handshake msgs are 50 B. For DATA, AEAD overhead is
  1 (type) + 8 (counter) + 16 (tag) = **25 B**, so usable plaintext per frame =
  `MTU − 3 − 25 = MTU − 28`. Longer replies are fragmented by the channel (§6). In plaintext
  mode the device never cuts a message: a reply longer than one notification comes as
  `err reply_lost`, and `out` batches are split to fit (§7).
- Types: `0x01 HELLO`, `0x02 HELLO_ACK`, `0x03 CONFIRM`, `0x04 CONFIRM_ACK`, `0x05 REJECT`,
  `0x10 DATA`.
- **REJECT** (device → app, best effort, right before the device aborts) = `0x05 ‖ reason ‖ …`.
  A REJECT may grow at its end: the app reads at least the type and the reason, and treats an
  unknown reason as a generic failure. Reasons: `0x01` no `blesecret` on the device, `0x02`
  wrong passphrase (or tampering), `0x03` DATA on a renewed console session (connect again),
  `0x04` **version**: `05 04 ‖ deviceVersion(1)` for a HELLO of another channel version or
  shorter than 50 bytes. The app shows 0x04 as "the app and firmware speak different console
  channel versions; update", never as a wrong passphrase.

## 4. Primitives
- **X25519** (RFC 7748) · **HKDF-SHA256** (RFC 5869) · **ChaCha20-Poly1305-IETF**
  (RFC 8439; 12-byte nonce, 16-byte tag, **empty AAD**).
- **PSK** = `PBKDF2-HMAC-SHA256(passphrase_utf8, salt = ASCII "HW1-SC-v1", iters = 100000,
  dkLen = 32)`.

## 5. Handshake (app = initiator)
```
1. App → REQUEST : HELLO       = 0x01 ‖ 0x01 ‖ appEphPub(32) ‖ appNonce(16)   // 50 B
2. Dev → RESPONSE: HELLO_ACK   = 0x02 ‖ 0x01 ‖ devEphPub(32) ‖ devNonce(16)   // 50 B (or more)
3. both: ss = X25519(ownEphPriv, peerEphPub)        // raw 32 B, no hashing
4. both: K  = HKDF-SHA256(ikm = ss ‖ PSK,
                          salt = appNonce ‖ devNonce,
                          info = ASCII "HW1-SC-v1", L = 64)
         K_c2d = K[0:32]   (app→device)
         K_d2c = K[32:64]  (device→app)
5. App → REQUEST : CONFIRM     = 0x03 ‖ AEAD(K_c2d, nonce(c2d,0), pt="ok")  // dev verifies
6. Dev → RESPONSE: CONFIRM_ACK = 0x04 ‖ AEAD(K_d2c, nonce(d2c,0), pt="ok")  // app verifies
   any AEAD-open failure ⇒ wrong PSK / MITM ⇒ both sides drop the link
```
- `nonce(dir, counter)` = `dirTag(4 B, big-endian) ‖ counter(8 B, big-endian)` = 12 B.
  `dirTag`: **c2d = 0x00000000**, **d2c = 0x00000001**.
- `"ok"` = bytes `6f 6b`. AAD is empty everywhere.
- Byte 1 of HELLO / HELLO_ACK is the **channel version**, 1. Version N keys with the label
  `"HW1-SC-v<N>"`, so a label change is always a version change. HELLO and HELLO_ACK may grow at
  their end: a reader takes the first 50 bytes. The app refuses a HELLO_ACK of another version
  (or shorter than 50 bytes) with the same version message as REJECT 0x04.

## 6. Data phase
```
msg = 0x10 ‖ counter(8, BE) ‖ AEAD(K_dir, nonce(dir, counter), plaintext)
```
- `counter` is sent in the clear (it is the nonce input); receiver uses it to build the
  nonce and to enforce monotonicity.
- Counters are **per-direction, strictly monotonic, start at 1** (0 was used by CONFIRM),
  never reused. app→device uses `K_c2d`/c2d; device→app uses `K_d2c`/d2c.
- `plaintext` app→device = one request line `@<id> <command>` (§7). Device→app plaintext
  carries the 5-byte reply-fragment header `[ver][msgId LE16][fragIdx][fragCount]` (ver 0x01
  text, 0x02 binary); one message = all fragments of one msgId.
- Receiver MUST reject `counter ≤ last_accepted` (replay/out-of-order) and reject on tag
  failure.

## 7. Login / commands: request ids and verdicts
`login <user> <pass>` and all commands run **inside** the data phase (as DATA plaintext), each
as a framed request (`BLE_ConsoleReply.h`; the same form in plaintext mode and on the phone link):

```
request  →  @<id> <command line>                 <id> = 1–8 lowercase hex, one space
reply    ←  @<id> ok <len>\n<body>
            @<id> err <code> <len>\n<body>        exactly one per request, one message
output   ←  @<id> out <len>\n<bytes>              zero or more before the reply
```
- `<len>` = the bytes after the header line (decimal, no trailing newline). A message is a reply
  only when its header parses, its id is outstanding and `<len>` matches.
- `ok`/`err` is the executor's verdict; the body is the same text or JSON as before. Codes:
  `failed`, `bad_request` (a usage error: `Usage: …`, invalid or too many arguments, a value
  that is not a number / on-off / decimal, a line over 511 bytes), `unknown_command`, `denied`,
  `auth_required`, `auth_failed`, `locked_out`, `busy` (the command did **not** run: queue full,
  no memory; the app retries a page request once), `reply_lost` (the command **ran** but its
  reply could not be delivered: no memory, or too long for one plaintext notification; never
  retried, shown as "the command ran but its reply was lost"), `secure_channel_required`; an
  unknown code reads as `failed`. `versions` reports this form as `console_reply_format` (1);
  the app reads `versions json` once after sign-in and raises an "update the app or firmware"
  notice on another value.
- `out` carries the lines a command printed (batches ≤ 512 B; in plaintext mode each batch is
  split into pieces that fit one notification, `MTU − 3`, each with its own header and cut at a
  line end where one falls in the piece; the app joins a line cut between pieces) and, as a **binary** message
  (fragment ver 0x02), the raw body of `fileread … bin`: `@<id> out <len>\n` + the bytes. The
  `fileread` JSON (`enc:"raw"`) follows as that request's `ok` reply.
- The `@<id> ` prefix counts toward the device's 511-byte line limit, and the whole request
  line must fit one DATA frame (`MTU − 28`); the app sizes its commands for that.
- Sign-in comes from the framed results: `login` → `ok [ble] Login successful. User: <u>[ (admin)]`,
  `err auth_failed [ble] Authentication failed.` (always, for a wrong user or password),
  `err locked_out [ble] Login locked out. Retry in N seconds.`, `err failed` with its own text
  (`[ble] Login unavailable: the account store could not be read. Retry.`, or `[ble] Login not
  completed: the connection changed. Log in again.`), which the app shows as such, never as a
  wrong password; `logout` → `ok [ble] Logged
  out.`; any command on a session that needs a login → `err auth_required`. A successful login
  or logout starts a new session on the device, which answers nothing admitted under the old one.
- Unsolicited messages never carry a header: `#NOTIF` cards, the `outble` mirror,
  `[ble] Session expired for user '<u>'` (matched at the start of a line; it signs out and ends
  every request in flight). The plaintext refusal of a device that requires the channel is
  framed like any reply: `@<id> err secure_channel_required <len>\nSecure channel required …`
  (an unframed write gets the bare line, which completes nothing).
- Known gap (firmware): a few commands' printed lines can still arrive unframed before the
  framed reply (they go to the console and never complete a request), and a dropped secure frame
  gets no reply at all, so every request has a timeout.

## 8. STATUS / Device Info
The app reads Device Info (`180A`) and may read STATUS (`…de03`) as **plaintext GATT
reads**, outside the channel. Please keep those readable without the channel (non-
sensitive). If you encrypt/disable them in secure mode, tell me and I'll gate those reads.

## 9. Multi-connection — IMPORTANT
Each connection performs its **own** handshake → **distinct per-connection keys**. The
plaintext "broadcast the same reply to all clients with a `[ble conn:<id>]` prefix" model
**cannot send one ciphertext to all** in secure mode. The device must encrypt each
client's RESPONSE with **that client's** session key (per-connection state). Flagging this
as the main architectural implication on the firmware side.

## 10. Test vectors (validate against these — fixed, non-random inputs)
> These are the app's original (pre-version-byte) vectors, kept for the key schedule, CONFIRM
> and DATA, which did not change; HELLO / HELLO_ACK below now carry the version byte. The
> authoritative set is the firmware's `secure_channel_v1_vectors.json` (see the status note).

Inputs:
- `passphrase = "test-passphrase"`
- `appEphPriv = 0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20`
- `devEphPriv = 2122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f40`
- `appNonce   = a0a1a2a3a4a5a6a7a8a9aaabacadaeaf`
- `devNonce   = b0b1b2b3b4b5b6b7b8b9babbbcbdbebf`

Expected:
```
PSK (PBKDF2)       = bb2618c01518a49da4508693a69e803efd6f4bd24f7a67adb53eb5c97a60b8ff
appEphPub          = 07a37cbc142093c8b755dc1b10e86cb426374ad16aa853ed0bdfc0b2b86d1c7c
devEphPub          = 5869aff450549732cbaaed5e5df9b30a6da31cb0e5742bad5ad4a1a768f1a67b
X25519 shared (ss) = a84dc7c3c8f058b1b2dc4cd1e9b5dc0a7987f88b6a9564cde3391fc421159e77
K_c2d              = 613cb9d4d1f08af8d37bf2e6eac0cc51b2f6151a0e97a171d3c5761b8f05368b
K_d2c              = 01bf12a0d6e3b1ef2d024894cd213f6ffb72788c033bdb90fb68666451bc6be1
HELLO       (c->d) = 010107a37cbc142093c8b755dc1b10e86cb426374ad16aa853ed0bdfc0b2b86d1c7ca0a1a2a3a4a5a6a7a8a9aaabacadaeaf
HELLO_ACK   (d->c) = 02015869aff450549732cbaaed5e5df9b30a6da31cb0e5742bad5ad4a1a768f1a67bb0b1b2b3b4b5b6b7b8b9babbbcbdbebf
CONFIRM     (c->d) = 032a690c7bf82c3bb321b0c10cf971a71568a1
CONFIRM_ACK (d->c) = 04b20a930da943f0801f14f7e7696496210c71
DATA "help" ctr=1  = 1000000000000000017d06562d2d6324e923d16e3d38c373b5ed3f5437
```
If your `CONFIRM` / `DATA` ciphertext bytes match these exactly, your X25519, HKDF, nonce
layout, and ChaCha20-Poly1305 are all correct. (X25519 private keys are used raw; RFC 7748
clamping is applied internally by both libsodium and the app's BouncyCastle.)

## 11. Please confirm
1. **Empty AAD** everywhere (yes in this spec).
2. **Per-connection encryption** (§9) — not broadcast.
3. STATUS / Device Info remain plaintext reads (§8)?
4. Chunking plan for replies > `MTU − 28` (else long output truncates).
5. v1 mode model = passphrase configured on both sides; first REQUEST in secure mode is
   `HELLO` (50 B, version byte 1).
