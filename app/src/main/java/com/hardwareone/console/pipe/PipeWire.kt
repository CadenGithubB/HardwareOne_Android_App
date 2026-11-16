package com.hardwareone.console.pipe

import java.util.UUID

/**
 * HardwareOne phone link (the BLE relay pipe), inner protocol v2: fixed wire values. They mirror
 * the firmware's `BLE_PhonePipeCore.h` (namespace hw1pipe) and firmware-009 §5 byte for byte;
 * change them only together with the firmware. Inner-frame integers are little-endian; the
 * HW1-PIPE-v1 secure channel that carries every inner frame ([PipeSecureChannel]) is unchanged
 * from v1 and uses big-endian counters.
 *
 * v2 slots are fixed by class: 0–1 relay (TCP through the phone), 2 the app console (an OPEN of
 * address type [CONSOLE_TYPE], which never becomes a socket).
 */
object PipeWire {
    val SERVICE_UUID: UUID = UUID.fromString("b7e10000-6f7d-4b2e-a8c4-3d9f5021c6a0")
    /** Device → phone. Write without response (write command) only. */
    val RX_UUID: UUID = UUID.fromString("b7e10001-6f7d-4b2e-a8c4-3d9f5021c6a0")
    /** Phone → device. Notify only. */
    val TX_UUID: UUID = UUID.fromString("b7e10002-6f7d-4b2e-a8c4-3d9f5021c6a0")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    /** Header byte 0 of every inner frame the phone sends and accepts. */
    const val VERSION = 2
    const val HEADER = 12
    /** Largest ATT value either side uses, even at ATT MTU 517. */
    const val VALUE_CAP = 512
    /** Smallest inner max_value either side may offer or choose. */
    const val MIN_VALUE = 20
    /** Stage 4 refuses a subscription below this negotiated ATT MTU (V = 61, P = 36). */
    const val MIN_MTU = 64
    /** Secure DATA framing around each inner frame: type, counter(8), tag(16). */
    const val SECURE_OVERHEAD = 25
    /** One control-message reassembly buffer per direction. */
    const val CONTROL_CAP = 272
    /** Per-stream, per-direction byte buffer, and the most credit may run ahead of consumption. */
    const val WINDOW = 4096
    /** HELLO and HELLO_ACK both carry 3: two relay slots and the console. */
    const val MAX_STREAMS = 3
    const val RELAY_SLOTS = 2
    /** The console's slot index (after the relay slots). */
    const val CONSOLE_SLOT = 2
    /**
     * Worst legal queue per side: per slot an end message for the old id, an OPEN reply for the
     * new one and one CREDIT (3 × 3), plus PING, PONG and LINK_STATE. A 13th message is RESOURCES.
     */
    const val CONTROL_QUEUE = 12
    const val FIRST = 0x01
    const val LAST = 0x02
    /**
     * Receive limit the phone grants a relay stream in OPEN_OK: the design's initial window, as in
     * the firmware's goldens. The phone's credit rule then grants consumed + 4096 (erratum 5).
     */
    const val INITIAL_LIMIT = 1024L
    /** The console's OPEN_OK limit (firmware-009 §6.2 #4); its credit is consumed + 4096 too. */
    const val CONSOLE_LIMIT = 4096L
    const val U32_MAX = 0xFFFF_FFFFL

    /** The console OPEN: `limit u32 | port u16 = 1 | type u8 = 4 (LOCAL) | len u8 = 0`. Wire-only, never a destination. */
    const val CONSOLE_TYPE = 4
    const val CONSOLE_PORT = 1

    /** P4 flag byte (HELLO / LINK_STATE): bit 0 CONSOLE_OFFERED; any other bit is BAD_PROTOCOL. */
    const val P4_CONSOLE_OFFERED = 0x01
    const val P4_FLAG_MASK = P4_CONSOLE_OFFERED
    /** Phone flag byte (HELLO_ACK / LINK_STATE): bit 0 RELAY_ON, bit 1 CONSOLE_WANTED. */
    const val PHONE_RELAY_ON = 0x01
    const val PHONE_CONSOLE_WANTED = 0x02
    const val PHONE_FLAG_MASK = PHONE_RELAY_ON or PHONE_CONSOLE_WANTED

    /**
     * The version signal (firmware-009 §5.4, §6.2 #8): the phone's first and only inner frame when
     * the device's HELLO carries any inner version other than [VERSION]. A stream-0 RESET 2 at
     * sequence 0 under a **v1** header byte, exactly `01 25 0000 00000000 0200 03 00 | 0200`; it is
     * deliberately not built from [VERSION], so a v1 P4 (which knows only header byte 1) reads it.
     */
    val VERSION_SIGNAL: ByteArray get() = byteArrayOf(0x01, 0x25, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x02, 0x00, 0x03, 0x00, 0x02, 0x00)

    const val HELLO_DEADLINE_MS = 3_000L
    const val REASSEMBLY_DEADLINE_MS = 2_000L
    /**
     * One TCP connect attempt per OPEN, DNS included, from the reassembled OPEN to its answer. The
     * agreed ceiling is 3 s (A-1); 2.5 s leaves the P4's OPEN response allowance some margin.
     */
    const val CONNECT_DEADLINE_MS = 2_500L
    /** The relay PING: this long without any device frame while a relay stream is open. */
    const val PING_IDLE_MS = 5_000L
    const val PONG_DEADLINE_MS = 5_000L
    /**
     * Nothing received for this long ends the session (DEADLINE). The P4's link PING comes after
     * 60 s of RX or TX idleness, so a healthy link never trips it; it bounds a stale READY.
     */
    const val SILENCE_MS = 150_000L
    const val CREDIT_COALESCE_BYTES = 512L
    const val CREDIT_COALESCE_MS = 100L
    /** At most one LINK_STATE queued per this long, measured from queue time (as on the P4). */
    const val LINK_STATE_SPACING_MS = 1_000L

    /** `V = min(ATT_MTU - 3, 512)`; 0 when the MTU is below the ATT minimum. */
    fun valueLimit(mtu: Int): Int = if (mtu < 23) 0 else minOf(mtu - 3, VALUE_CAP)

    /** `P = V - 25`, the largest inner frame one secure DATA value carries; 0 below [MIN_MTU]. */
    fun frameLimit(mtu: Int): Int = if (mtu < MIN_MTU) 0 else valueLimit(mtu) - SECURE_OVERHEAD

    fun get16(b: ByteArray, o: Int): Int = (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8)
    fun get32(b: ByteArray, o: Int): Long = get16(b, o).toLong() or (get16(b, o + 2).toLong() shl 16)
    fun put16(b: ByteArray, o: Int, v: Int) {
        b[o] = v.toByte()
        b[o + 1] = (v ushr 8).toByte()
    }
    fun put32(b: ByteArray, o: Int, v: Long) {
        put16(b, o, (v and 0xffff).toInt())
        put16(b, o + 2, ((v ushr 16) and 0xffff).toInt())
    }
}

enum class PipeOp(val code: Int) {
    HELLO(0x01), HELLO_ACK(0x02),
    OPEN(0x10), OPEN_OK(0x11), OPEN_ERR(0x12),
    DATA(0x20), CREDIT(0x21), FIN(0x22), CLOSE(0x23), CLOSE_ACK(0x24), RESET(0x25),
    PING(0x30), PONG(0x31),
    /** v2: stream 0, a full snapshot of the sender's flag byte (u32 LE, bits 8–31 zero), READY only. */
    LINK_STATE(0x32);

    companion object {
        private val byCode = entries.associateBy { it.code }
        fun of(code: Int): PipeOp? = byCode[code]
    }
}

/**
 * Fixed numeric errors, known on the wire as 1..18 (OPEN_ERR, stream RESET and stream-0 RESET
 * alike; 19 and above is BAD_PROTOCOL). Never accompanied by OS/network text on the wire or in logs.
 */
enum class PipeError(val code: Int) {
    BAD_PROTOCOL(1), UNSUPPORTED_VERSION(2), NOT_AUTHORIZED(3), TARGET_DENIED(4), VPN_UNAVAILABLE(5),
    DNS_FAILED(6), CONNECT_FAILED(7), CONNECT_TIMEOUT(8), BUSY(9), NO_RESOURCES(10), TCP_IO(11),
    FLOW_VIOLATION(12), DEADLINE(13), CANCELLED(14), DISPLAY_PRIORITY(15),
    /** v2: refuses a stream (relay off or no destination; the console not wanted). The session continues. */
    SERVICE_OFF(16),
    /** v2: refuses a stream the phone cannot serve (a console OPEN on a port other than 1). */
    UNSUPPORTED(17),
    /** v2: the stream-0 RESET the phone sends when the app lifecycle stops the link. */
    PAUSED(18);

    companion object {
        private val byCode = entries.associateBy { it.code }
        fun of(code: Int): PipeError? = byCode[code]
    }
}

/** Fixed-capacity byte ring. Never grows; callers bound every push by [space]. Released bytes are zeroed. */
class ByteRing(val capacity: Int) {
    private val bytes = ByteArray(capacity)
    private var head = 0
    var size = 0
        private set
    val space: Int get() = capacity - size

    fun clear() {
        head = 0
        size = 0
        bytes.fill(0)
    }

    fun push(src: ByteArray, off: Int, n: Int): Int {
        val count = minOf(n, space)
        for (i in 0 until count) bytes[(head + size + i) % capacity] = src[off + i]
        size += count
        return count
    }

    fun peek(dst: ByteArray, off: Int, n: Int): Int {
        val count = minOf(n, size)
        for (i in 0 until count) dst[off + i] = bytes[(head + i) % capacity]
        return count
    }

    fun drop(n: Int) {
        require(n in 0..size)
        // Console commands and relay plaintext pass through here: wipe what is released.
        for (i in 0 until n) bytes[(head + i) % capacity] = 0
        head = (head + n) % capacity
        size -= n
    }
}
