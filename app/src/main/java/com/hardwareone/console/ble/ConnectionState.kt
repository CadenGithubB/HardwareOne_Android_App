package com.hardwareone.console.ble

/**
 * Phases of the firmware-mandated connect sequence:
 * connect → discover → MTU → enable notifications → ready.
 *
 * Authentication (login) is tracked separately ([BleManager.authenticated]) because the
 * link is "ready" for I/O before the app-layer login succeeds.
 */
sealed interface ConnectionState {
    data object Disconnected : ConnectionState
    data object Scanning : ConnectionState
    data class Connecting(val deviceName: String) : ConnectionState
    data class DiscoveringServices(val deviceName: String) : ConnectionState
    data class NegotiatingMtu(val deviceName: String) : ConnectionState
    data class EnablingNotifications(val deviceName: String) : ConnectionState

    /** Running the app-layer secure-channel handshake (X25519/ChaCha20-Poly1305). */
    data class Securing(val deviceName: String) : ConnectionState

    /** Link up, notifications enabled. Ready to send commands (log in first). */
    data class Ready(val deviceName: String, val mtu: Int) : ConnectionState

    /** Terminal failure for the current attempt; carries a human-readable reason. */
    data class Failed(val reason: String) : ConnectionState
}

/** The device name carried by the connecting/connected states; null for disconnected/scanning/failed. */
fun deviceNameOrNull(state: ConnectionState): String? = when (state) {
    is ConnectionState.Connecting -> state.deviceName
    is ConnectionState.DiscoveringServices -> state.deviceName
    is ConnectionState.NegotiatingMtu -> state.deviceName
    is ConnectionState.EnablingNotifications -> state.deviceName
    is ConnectionState.Securing -> state.deviceName
    is ConnectionState.Ready -> state.deviceName
    else -> null
}

/** A device surfaced by a scan, deduplicated by MAC address. */
data class DiscoveredDevice(
    val address: String,
    val name: String,
    val rssi: Int,
)

/** Live details of the connected device, for the "Device" menu. Null when disconnected. */
data class DeviceInfo(
    val name: String,
    val address: String,
    val mtu: Int = 0,
    val secure: Boolean = false,
    val firmware: String? = null,
    val model: String? = null,
    val manufacturer: String? = null,
    /** The console runs over the phone link's console stream; [address] is then empty (never shown). */
    val viaLink: Boolean = false,
)

/** A line destined for the on-screen console, tagged for colouring. */
data class BleMessage(val text: String, val kind: Kind) {
    enum class Kind { INCOMING, INFO, ERROR }
}

/**
 * The reply to a captured command (one diverted off the console), keyed by [tag]: the body of
 * its framed `ok`/`err` reply. [timedOut] is true when nothing came back in time (or the request
 * could not be sent, or its session ended). A command the device refused with a text body has an
 * empty [text] and [failure] set; a refusal with a JSON body (`{"success":false,…}`) keeps the
 * JSON in [text] for the page to read, as before. [code] is the err code (null for `ok`).
 * [binary] is the raw body of a `fileread … bin` window that came with this reply (never decoded).
 */
data class Capture(
    val tag: String,
    val text: String,
    val timedOut: Boolean,
    /** The first line of the device's text refusal (`Error: …`, `Usage: …`, `Unknown command: …`). */
    val failure: String? = null,
    val code: String? = null,
    val binary: ByteArray? = null,
)

/**
 * The outcome of a checked command ([ConsoleCore.sendForVerdict]).
 * [line] is the first line of its framed reply's body, or the whole JSON object when JSON was
 * expected; null when no reply came in time ([timedOut]). [lines] is every line the command
 * printed (its `out` messages), then its reply body's lines. [ok] is the executor's verdict
 * (null without a reply) and [code] the err code.
 */
data class CommandVerdict(
    val line: String?,
    val lines: List<String>,
    val timedOut: Boolean,
    val ok: Boolean? = null,
    val code: String? = null,
) {
    /** The device answered and refused the command (its executor said err). */
    val refused: Boolean get() = ok == false

    /**
     * The command ran but its reply could not be delivered (`err reply_lost`): its outcome is
     * unknown, so it is never sent again blindly. Also [refused] (no success to read).
     */
    val replyLost: Boolean get() = code == ConsoleReply.Codes.REPLY_LOST
}

/** A sign-in problem reported by the device: [kind] and the device's own line. */
data class AuthNotice(val kind: CommandReply.AuthEvent, val line: String)

/** Bytes transferred over the current BLE link this session (raw GATT payloads, or console records on the phone link). */
data class BleTraffic(val rxBytes: Long, val txBytes: Long)
