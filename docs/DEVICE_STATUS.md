# Device Status page — `status json` contract

The **Device status** page (Devices ▾ → *Status*) is populated entirely over the
existing command channel — **no web/HTTP dependency**. It sends the literal command
`status json` and parses the single JSON object that comes back.

This file is the app-side record of the firmware contract. The firmware is the source of
truth; if the schema changes there, update [`DeviceStatus.kt`](../app/src/main/java/com/hardwareone/console/ble/DeviceStatus.kt).

## How the app talks to it

1. The page sends `status json` via the **off-console capture** path
   (`BleManager.sendCaptured(..., tag = "status")`) so the JSON never spams the console.
2. It goes out as a framed request, `@<id> status json`, and the device answers with exactly
   one message `@<id> ok <len>\n<json>` (or `@<id> err <code> <len>\n<reason>`;
   `BLE_ConsoleReply.h`). The reply is the capture's only when its id is the one outstanding and
   `<len>` matches (`ConsoleCore`); a 5 s timeout covers "no reply" (a dropped secure frame is
   never answered).
3. The assembled text is `JSON.parse`d once (`DeviceStatus.parse`). On parse failure or
   timeout the page shows "unavailable" and retries on the next tick.
4. While the page is open it re-requests every **3 s** (request/response — there is no
   push/subscribe). Polling stops when the page is closed.

Over a secure channel the reply is encrypted + chunked like every other command result, and over
the phone link it arrives as TEXT records of the console stream; reassembly is identical.

## Notes that shaped the parser

- The schema version is top-level **`schema`** (older builds: **`v`**); the parser reads either.
  Parsed but not yet branched on.
- **`status json`** returns the **compact** form (~800 B); it omits the unbounded I²C
  per-device list (`i2c.deviceList`) that only the web `/api/system` includes.
- Plain `status` typed in the console is the human-readable text form and is **not** parsed —
  it streams to the console as before.
- The command needs an **authenticated session** when BLE auth is enabled (the app logs
  in first anyway). `status` itself is not admin-only.
- **Failure (firmware 1.0):** a status the device can't build is an `err` reply with a text
  body, e.g. `Error: The status document does not fit one reply. …` or the out-of-memory error.
  It ends the capture at once (`Capture.failure`, with `Capture.code`), the page shows the
  device's reason, keeps the last snapshot and retries on the next tick. `err auth_required`
  signs the app out; `err busy` (not queued) is retried once by the request layer. The old
  `{"error":"oom"}` object is gone; a JSON error object is not parsed as a status.

## I²C device list — `devices json` (lazy-loaded)

`status json` deliberately omits the per-device I²C list to keep the BLE blob small
(~800 B). The list is fetched **on demand** by a dedicated command when the user expands
the I²C card:

```
devices json  →  {"v":1,"count":3,"devices":[{"name":"DS3231","addr":104,"bus":0}, ...]}
```

- `addr` is **decimal** (104 == `0x68`); the app renders it as hex (`I2cDevice.addrHex`).
- Same shared firmware builder as the web dashboard, so the BLE / CLI / web lists can't drift.
- Captured via the same off-console path under tag `devices`. Every request carries its own
  id, so a `devices json` request and the 3 s `status json` poll can never take each other's
  reply; page requests still go out one at a time (`ConsoleCore.PAGE_WINDOW`).
- The card shows `connectivity.i2c.devices` (the count) immediately; the full list loads on
  first expand and is cached until the page is closed.

## Field handling

- `system_time == ""` → "— (not synced)".
- `net.ip == ""` → render "disconnected", skip the signal/SSID rows; MAC always shown.
- Every `connectivity.*` sub-object is **optional** — absent means "not in this build", so
  the card is simply not rendered (never shown as "off").
- `connectivity.espnow.enabled` and `connectivity.mqtt.enabled` mean **start at boot**
  (`espnowAutoStart` / `mqttAutoStart`), shown as "Start at boot". The live state is
  `espnow.running` and `mqtt.connected`.
- `storage.total_kb` / `used_kb` / `free_kb` are **left out** when the device has no reading
  (LittleFS not ready, driver error); the page shows "unavailable", never 0 KB.

See the firmware-side contract for the full schema; the Kotlin model mirrors it
key-for-key.
