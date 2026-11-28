package com.hardwareone.console.pipe

import java.util.UUID

/**
 * HardwareOne phone link (the firmware's "phone link v2"; wire version byte 1): fixed wire values.
 * They mirror the firmware's `BLE_PhonePipeCore.h` (namespace hw1pipe) byte for byte; change them
 * only together with the firmware. Inner-frame integers are little-endian; the HW1-PIPE-v1 secure
 * channel that carries every inner frame ([PipeSecureChannel]) uses big-endian counters.
 *
 * Three stream slots by class: 0 and 1 relay (TCP through the phone), 2 the app console (OPEN
 * address type 4, port 1). Both sides announce a flag byte in HELLO / HELLO_ACK and LINK_STATE, and
 * a capability word in HELLO / HELLO_ACK.
 *
 * Extension rules (firmware 1.0; additions never change the version byte): message sizes are
 * minimums, read up to the fields this side knows; unknown flag and capability bits are ignored,
 * except the must-understand bits ([FRAME_MUST_UNDERSTAND], [FLAG_MUST_UNDERSTAND]), which fail
 * the session with [PipeError.MUST_UNDERSTAND]; after READY an unknown op is answered
 * [PipeOp.UNSUPPORTED] and skipped; a nonzero error code this side does not know is a failure
 * without a name ([PipeError.OTHER]), never a protocol error.
 */
object PipeWire {
    val SERVICE_UUID: UUID = UUID.fromString("b7e10000-6f7d-4b2e-a8c4-3d9f5021c6a0")
    /** Device → phone. Write without response (write command) only. */
    val RX_UUID: UUID = UUID.fromString("b7e10001-6f7d-4b2e-a8c4-3d9f5021c6a0")
    /** Phone → device. Notify only. */
    val TX_UUID: UUID = UUID.fromString("b7e10002-6f7d-4b2e-a8c4-3d9f5021c6a0")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val VERSION = 1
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
    /** HELLO and HELLO_ACK both carry exactly 3: two relay slots, then the console slot. */
    const val MAX_STREAMS = 3
    const val RELAY_SLOTS = 2
    const val CONSOLE_SLOT = 2
    /**
     * Worst legal queue: per slot an end message for the old ID, the OPEN reply and a CREDIT for
     * the new one, plus PING, PONG, LINK_STATE and UNSUPPORTED (3 × 3 + 4). A 14th entry is
     * NO_RESOURCES.
     */
    const val CONTROL_QUEUE = 13
    /**
     * Header byte 10 (frame flags): FIRST / LAST fragment a control message (DATA carries
     * neither); bits 2-3 are reserved (sent 0, ignored); bits 4-7 are must-understand: one of them
     * set fails the session with MUST_UNDERSTAND. Header byte 11 is reserved (sent 0, ignored).
     */
    const val FIRST = 0x01
    const val LAST = 0x02
    const val FRAME_MUST_UNDERSTAND = 0xF0
    /** Minimum body sizes; a longer message is read up to the fields this side knows. */
    const val HELLO_SIZE = 16
    const val HELLO_ACK_SIZE = 24
    const val UNSUPPORTED_SIZE = 4
    /**
     * Receive limit the phone grants in OPEN_OK: the design's initial window, as in the firmware's
     * goldens. Every later CREDIT grants consumed + 4096 (Q11).
     */
    const val INITIAL_LIMIT = 1024L
    /** OPEN_OK limit for the console stream (its whole window). */
    const val CONSOLE_LIMIT = 4096L
    /** The console's OPEN: address type 4 (local), port 1, no host. */
    const val CONSOLE_PORT = 1
    const val U32_MAX = 0xFFFF_FFFFL

    /**
     * Flag bytes. A bit this side does not know is ignored, except the must-understand bits
     * [FLAG_MUST_UNDERSTAND]: one of those set fails the session with MUST_UNDERSTAND.
     */
    const val FLAG_MUST_UNDERSTAND = 0xC0
    /** The P4's flag byte (HELLO, its LINK_STATE). */
    const val P4_CONSOLE_OFFERED = 0x01
    const val P4_FLAG_MASK = P4_CONSOLE_OFFERED
    /** The phone's flag byte (HELLO_ACK, its LINK_STATE). The P4 relays only while RELAY_ON is set. */
    const val PHONE_RELAY_ON = 0x01
    const val PHONE_CONSOLE_WANTED = 0x02
    const val PHONE_FLAG_MASK = PHONE_RELAY_ON or PHONE_CONSOLE_WANTED

    /**
     * Capability word (u32: HELLO byte 12, HELLO_ACK byte 20): the optional features each side
     * has. Both use only the bits both announce ([PipeSession.caps]); a bit this side does not
     * know is ignored. Without the common relay bit the P4 reads RELAY_ON as 0 and opens no relay
     * stream; without the common console bit it reads CONSOLE_WANTED as 0 and opens no console.
     */
    const val CAP_RELAY = 0x01L
    const val CAP_CONSOLE = 0x02L
    /** The bits this app knows (and implements). */
    const val CAP_KNOWN = CAP_RELAY or CAP_CONSOLE

    const val HELLO_DEADLINE_MS = 3_000L
    const val REASSEMBLY_DEADLINE_MS = 2_000L
    /**
     * One TCP connect attempt per OPEN, DNS included, from the reassembled OPEN to its answer. The
     * agreed ceiling is 3 s (A-1); 2.5 s leaves the P4's OPEN response allowance some margin.
     */
    const val CONNECT_DEADLINE_MS = 2_500L
    const val PING_IDLE_MS = 5_000L
    const val PONG_DEADLINE_MS = 5_000L
    const val CREDIT_COALESCE_BYTES = 512L
    const val CREDIT_COALESCE_MS = 100L
    /** Our CLOSE (console only) must be answered by CLOSE_ACK within this, from its submission. */
    const val CLOSE_ACK_DEADLINE_MS = 2_000L
    /** LINK_STATE at most once a second, measured from queue time (as the P4 does). */
    const val LINK_STATE_SPACING_MS = 1_000L
    /**
     * Session watchdog: no P4 frame at all for this long fails the session (DEADLINE). The P4
     * PINGs after 60 s idle, so a live link is never this quiet.
     */
    const val SILENCE_MS = 150_000L

    /**
     * The version signal: a stream-0 RESET 2 under a version-1 header at sequence 0, sent as the
     * phone's first inner frame instead of HELLO_ACK when the P4's HELLO carries another inner
     * version. The P4 accepts this exact frame under any version byte (BLE_PhonePipeCore.h).
     */
    fun versionReset(): ByteArray = byteArrayOf(1, 0x25, 0, 0, 0, 0, 0, 0, 2, 0, 3, 0, 2, 0)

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
    PING(0x30), PONG(0x31), LINK_STATE(0x32),
    /**
     * Stream 0, one control message: "I do not know op X" (body `op u8 | 0 u8 | stream u16`, at
     * least 4 bytes). The answer to an unknown op after READY; counted on receipt, never answered.
     */
    UNSUPPORTED(0x33);

    companion object {
        private val byCode = entries.associateBy { it.code }
        fun of(code: Int): PipeOp? = byCode[code]
    }
}

/**
 * Fixed numeric errors. Never accompanied by OS/network text on the wire or in logs. [OTHER] is not
 * a wire value: it stands for a nonzero code this app does not know, received in a RESET (the raw
 * number is kept beside it, [PipeSession.errorCode]); the phone never sends it.
 */
enum class PipeError(
    val code: Int,
    /** The short name the firmware prints for this code (`endReasonId`), e.g. `must-understand`. */
    val label: String,
) {
    BAD_PROTOCOL(1, "protocol"), UNSUPPORTED_VERSION(2, "version"), NOT_AUTHORIZED(3, "unauthorized"),
    TARGET_DENIED(4, "target"), VPN_UNAVAILABLE(5, "vpn"), DNS_FAILED(6, "dns"), CONNECT_FAILED(7, "connect"),
    CONNECT_TIMEOUT(8, "connect-timeout"), BUSY(9, "busy"), NO_RESOURCES(10, "resources"), TCP_IO(11, "tcp"),
    FLOW_VIOLATION(12, "flow"), DEADLINE(13, "deadline"), CANCELLED(14, "cancelled"), DISPLAY_PRIORITY(15, "display"),
    /** The service is off on this side: relay off (relay OPEN), console not wanted (console OPEN). */
    SERVICE_OFF(16, "service-off"),
    /** A console OPEN for a port other than 1. */
    UNSUPPORTED(17, "unsupported"),
    /** Stream-0 RESET: the phone is pausing or stopping the link (the ordinary end). */
    PAUSED(18, "paused"),
    /** A must-understand bit (header flags 0xF0, flag byte 0xC0) this side does not know: a newer peer. */
    MUST_UNDERSTAND(19, "must-understand"),
    /** A nonzero code this app does not know (a failure without a name). Never sent. */
    OTHER(0, "other");

    companion object {
        private val byCode = entries.filter { it != OTHER }.associateBy { it.code }
        /** The named code, null for 0 and for codes this app does not know. */
        fun of(code: Int): PipeError? = byCode[code]
        /** A received nonzero code: the named one, else [OTHER]. */
        fun received(code: Int): PipeError = byCode[code] ?: OTHER

        /** The short name for any code: the named one's [label], else `other`. */
        fun labelOf(code: Int): String = of(code)?.label ?: "other"

        /** What the user is told about a session that ended with [code], or null for no special text. */
        fun userText(code: Int): String? = when (of(code)) {
            MUST_UNDERSTAND -> "The device uses a link feature this app does not know: update the app"
            null -> if (code != 0) "The link ended with an error this app does not know (other, code $code)" else null
            else -> null
        }
    }
}

/**
 * Console CLOSE reasons (slot 2). The P4 sends 1..5; the phone may send 0..5 and the P4 answers
 * CLOSE_ACK. On a relay stream only 0 (normal) and 1 (cancelled) exist. A received reason this app
 * does not know (relay above 1, console above 5) is accepted and means "closed with an error".
 */
object PipeConsoleClose {
    const val NORMAL = 0
    const val ERROR = 1
    const val RENEWED = 2
    const val CONSOLE_OFF = 3
    const val NOT_WANTED = 4
    const val REVOKED = 5
    const val MAX = REVOKED
}

/** Fixed-capacity byte ring. Never grows; callers bound every push by [space]. */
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

    /** Drops [n] bytes from the front and zeroes them (they may be console plaintext). */
    fun drop(n: Int) {
        require(n in 0..size)
        for (i in 0 until n) bytes[(head + i) % capacity] = 0
        head = (head + n) % capacity
        size -= n
    }
}
