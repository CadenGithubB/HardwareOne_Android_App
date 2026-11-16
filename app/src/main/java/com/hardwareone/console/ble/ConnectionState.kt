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

/**
 * Live details of the connected device, for the "Device" menu. Null when disconnected.
 *
 * [address] is "" when [viaPipe]: the console is attached over the relay pipe's link, and that
 * device's address is never shown, logged or stored (widget prefs included).
 */
data class DeviceInfo(
    val name: String,
    val address: String,
    val mtu: Int = 0,
    val secure: Boolean = false,
    val firmware: String? = null,
    val model: String? = null,
    val manufacturer: String? = null,
    /** True when the console runs over the relay pipe's link ([BleManager.attach]). */
    val viaPipe: Boolean = false,
)

/**
 * Why the last attach over the relay pipe's link ended before Ready ([BleManager.attachProblem]).
 * [label] is short, for the pipe page's Console row.
 */
enum class AttachProblem(val label: String) {
    /** The link has no command service (`blemode phone-client`, or not glasses mode). */
    NO_CONSOLE("no console on the phone link"),
    /** No usable secure-channel passphrase in the app (none set, or it cannot be unlocked). */
    NO_PASSPHRASE("needs the secure-channel passphrase"),
    /** de03 reads `{"state":"unavailable"}`: `bleconsole off`, or no `blesecret`. */
    CONSOLE_OFF("console off on HardwareOne"),
    /** The handshake went unanswered and the status gave no reason. */
    NO_REPLY("HardwareOne did not answer"),
    /** Any other setup step failed or timed out. */
    SETUP("setup did not finish"),
}

/** A line destined for the on-screen console, tagged for colouring. */
data class BleMessage(val text: String, val kind: Kind) {
    enum class Kind { INCOMING, INFO, ERROR }
}

/**
 * The assembled reply to a captured command (one diverted off the console), keyed by [tag].
 * [text] is the raw reply body; [timedOut] is true when nothing came back in time.
 */
data class Capture(val tag: String, val text: String, val timedOut: Boolean)

/** Bytes transferred over the current BLE link this session (raw GATT payloads). */
data class BleTraffic(val rxBytes: Long, val txBytes: Long)
