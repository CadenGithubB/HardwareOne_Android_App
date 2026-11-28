package com.hardwareone.console.ble

import java.util.UUID

/**
 * The HardwareOne BLE contract, verified against the ESP32-S3 firmware (BLE_Server.h).
 *
 * The device advertises [COMMAND_SERVICE]; we scan/match by that UUID rather than by
 * the (user-configurable) advertised name. HardwareOne's ids share one private base,
 * `b7e1XXXX-6f7d-4b2e-a8c4-3d9f5021c6a0`: 0x00xx is the phone link (pipe), 0x01xx the console
 * (command) service. Firmware 1.0 has no other service (the old data streaming service is gone).
 */
object BleConstants {

    // --- Command service: the only service the direct console uses ---
    val COMMAND_SERVICE: UUID = UUID.fromString("b7e10100-6f7d-4b2e-a8c4-3d9f5021c6a0")

    /** WRITE / WRITE_NO_RESPONSE — send a request line (`@<id> <command>`) or a secure frame. */
    val REQUEST_CHAR: UUID = UUID.fromString("b7e10101-6f7d-4b2e-a8c4-3d9f5021c6a0")

    /** NOTIFY (has CCCD) — replies (`@<id> ok|err|out …`), notices or secure frames. */
    val RESPONSE_CHAR: UUID = UUID.fromString("b7e10102-6f7d-4b2e-a8c4-3d9f5021c6a0")

    /** READ — JSON {"state":...,"uptime":...,"rx":...,"tx":...}. */
    val STATUS_CHAR: UUID = UUID.fromString("b7e10103-6f7d-4b2e-a8c4-3d9f5021c6a0")

    // --- Standard Device Information service (0x180A) — optional, read after connect ---
    val DEVICE_INFO_SERVICE: UUID = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb")
    val MANUFACTURER_CHAR: UUID = UUID.fromString("00002a29-0000-1000-8000-00805f9b34fb")
    val MODEL_CHAR: UUID = UUID.fromString("00002a24-0000-1000-8000-00805f9b34fb")
    val FIRMWARE_CHAR: UUID = UUID.fromString("00002a26-0000-1000-8000-00805f9b34fb")

    /** Client Characteristic Configuration Descriptor (standard 0x2902). */
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    /** MTU we request. Firmware offers 517; Android typically grants 247–517. */
    const val TARGET_MTU = 517

    /**
     * Firmware reads a command line into a 512-byte buffer with its NUL (BLE_Server.cpp): 511
     * bytes, the `@<id> ` request prefix included.
     */
    const val MAX_COMMAND_BYTES = 511
}
