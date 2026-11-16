package com.hardwareone.console.pipe

/**
 * Phone link v2 console records: the byte layer inside the console stream (pipe slot 2). Pure: no
 * BLE, Android or threads. It mirrors the firmware's `BLE_PhonePipeConsoleCore.h` (namespace hw1rec)
 * as firmware-009 §5.2 and errata 1–4 state it, and fixture X4 (`phone_console_v2_records.json`)
 * checks it byte for byte.
 *
 * Record = `type u8 ‖ flags u8 (bit0 MORE, bits 1–7 zero) ‖ len u16 LE ‖ payload`.
 *  - P4 → phone: INFO (the first record, once), TEXT / BLOB (one message per MORE chain, at most
 *    [CHAIN_CAP] bytes), CARD, MIRROR, ABORT (cuts the open chain); TICKET is reserved (P3).
 *  - Phone → P4: COMMAND (one CLI line), BINARY (one OtaBleWire frame); RESUME is reserved (P3).
 *
 * The phone writes only COMMAND and BINARY ([encodeCommand], [encodeBinary]) and reads the P4's
 * records with [ConsoleReceiver].
 */
object ConsoleRecords {
    const val INFO = 0x01
    const val TEXT = 0x02
    const val BLOB = 0x03
    const val CARD = 0x04
    const val MIRROR = 0x05
    const val ABORT = 0x06
    const val TICKET = 0x07
    const val COMMAND = 0x81
    const val BINARY = 0x82
    const val RESUME = 0x83

    const val HEADER = 4
    const val MORE = 0x01
    /** Largest payload of any record, unknown types included. */
    const val PAYLOAD_MAX = 1024
    /** A TEXT or BLOB chain's payload bytes: CMD_RESULT_MAX (4096) plus headroom. */
    const val CHAIN_CAP = 4608
    const val INFO_MAX = 256
    const val TEXT_MAX = 1024
    const val CARD_MAX = 512
    const val MIRROR_MAX = 512
    /** One CLI line in a COMMAND record (INFO "line"). */
    const val COMMAND_MAX = 511
    /** The 12-byte OtaBleWire head plus one byte. */
    const val BINARY_MIN = 13
    /** The 12-byte head plus 477 bytes (INFO "bin"). */
    const val BINARY_MAX = 489
    const val UNKNOWN_MAX = 1024

    /** Every BINARY payload starts with these bytes: `00 'HW1OTA' 01`. */
    val OTA_MAGIC: ByteArray get() = byteArrayOf(0x00, 0x48, 0x57, 0x31, 0x4f, 0x54, 0x41, 0x01)

    /**
     * One COMMAND record for [line]: 1..[COMMAND_MAX] bytes with no LF (the phone-side rule; the
     * P4 itself takes any byte and maps CR, LF and TAB to space, erratum 4). Throws
     * IllegalArgumentException otherwise; [isValidCommand] checks first.
     */
    fun encodeCommand(line: ByteArray): ByteArray {
        require(isValidCommand(line)) { "COMMAND must be 1..$COMMAND_MAX bytes without a line feed (got ${line.size} bytes)" }
        return encode(COMMAND, line)
    }

    /**
     * One BINARY record for [frame]: [BINARY_MIN]..[BINARY_MAX] bytes starting with [OTA_MAGIC].
     * Throws IllegalArgumentException otherwise; [isValidBinary] checks first.
     */
    fun encodeBinary(frame: ByteArray): ByteArray {
        require(isValidBinary(frame)) { "BINARY must be $BINARY_MIN..$BINARY_MAX bytes starting 00 'HW1OTA' 01 (got ${frame.size} bytes)" }
        return encode(BINARY, frame)
    }

    fun isValidCommand(line: ByteArray): Boolean =
        line.size in 1..COMMAND_MAX && line.none { it == LF }

    fun isValidBinary(frame: ByteArray): Boolean {
        if (frame.size !in BINARY_MIN..BINARY_MAX) return false
        for (i in MAGIC.indices) if (frame[i] != MAGIC[i]) return false
        return true
    }

    // ---- Stateless rules, shared with the receiver (hw1rec typeSpec / skipped / headerFault) ----

    /** What a type is at the phone. dir: 0 unknown, 1 P4 → phone, 2 phone → P4. */
    internal class TypeSpec(val dir: Int, val reserved: Boolean, val more: Boolean, val min: Int, val max: Int)

    private val UNKNOWN_SPEC = TypeSpec(0, reserved = false, more = false, min = 0, max = UNKNOWN_MAX)

    internal fun typeSpec(type: Int): TypeSpec = when (type) {
        INFO -> TypeSpec(1, reserved = false, more = false, min = 1, max = INFO_MAX)
        TEXT, BLOB -> TypeSpec(1, reserved = false, more = true, min = 1, max = TEXT_MAX)
        CARD -> TypeSpec(1, reserved = false, more = false, min = 1, max = CARD_MAX)
        MIRROR -> TypeSpec(1, reserved = false, more = false, min = 1, max = MIRROR_MAX)
        ABORT -> TypeSpec(1, reserved = false, more = false, min = 0, max = 0)
        TICKET -> TypeSpec(1, reserved = true, more = false, min = 0, max = UNKNOWN_MAX)
        COMMAND -> TypeSpec(2, reserved = false, more = false, min = 1, max = COMMAND_MAX)
        BINARY -> TypeSpec(2, reserved = false, more = false, min = BINARY_MIN, max = BINARY_MAX)
        RESUME -> TypeSpec(2, reserved = true, more = false, min = 0, max = UNKNOWN_MAX)
        else -> UNKNOWN_SPEC
    }

    /** The phone skips (and counts) an unknown type and the reserved type addressed to it (TICKET). */
    internal fun skippedAtPhone(type: Int): Boolean {
        val s = typeSpec(type)
        return s.dir == 0 || (s.reserved && s.dir == 1)
    }

    /** The header rules at the phone, in the firmware's order; null when the header is sound. */
    internal fun headerFault(type: Int, flags: Int, len: Int): String? {
        if ((flags and MORE.inv()) != 0) return FAULT_FLAGS
        val s = typeSpec(type)
        if (s.dir != 0 && s.dir != 1) return FAULT_DIRECTION
        if ((flags and MORE) != 0 && !s.more) return FAULT_MORE
        if (len < s.min || len > s.max) return FAULT_LENGTH
        return null
    }

    // Fault names: the firmware's faultName(), as X4 spells them. They never carry record content.
    const val FAULT_FLAGS = "flags"
    const val FAULT_MORE = "more"
    const val FAULT_LENGTH = "length"
    const val FAULT_DIRECTION = "direction"
    const val FAULT_INTERLEAVE = "interleave"
    const val FAULT_CAP = "cap"
    const val FAULT_INFO_ORDER = "info-order"

    private const val LF: Byte = 0x0a
    private val MAGIC = OTA_MAGIC

    private fun encode(type: Int, payload: ByteArray): ByteArray {
        val out = ByteArray(HEADER + payload.size)
        out[0] = type.toByte()
        out[1] = 0
        out[2] = payload.size.toByte()
        out[3] = (payload.size ushr 8).toByte()
        payload.copyInto(out, HEADER)
        return out
    }
}

/** What the P4's console stream hands on, in order. toString never shows content. */
sealed interface ConsoleEvent {
    /** The INFO record's JSON (`{"v":1,"fw":…,"model":…,"line":511,"bin":489,"auth":true,"resume":false}`). */
    data class Info(val json: String) : ConsoleEvent {
        override fun toString(): String = "Info(${json.length} chars)"
    }

    /** One whole TEXT chain, UTF-8 decoded per chain (a character may straddle its records). */
    data class Text(val message: String) : ConsoleEvent {
        override fun toString(): String = "Text(${message.length} chars)"
    }

    /** One whole BLOB chain: a raw `fileread … bin` body, before its `enc:"raw"` TEXT header. */
    data class Blob(val bytes: ByteArray) : ConsoleEvent {
        override fun equals(other: Any?): Boolean = other is Blob && bytes.contentEquals(other.bytes)
        override fun hashCode(): Int = bytes.contentHashCode()
        override fun toString(): String = "Blob(${bytes.size} bytes)"
    }

    /** One notification card's JSON, without the `#NOTIF ` prefix the GATT path carries. */
    data class Card(val json: String) : ConsoleEvent {
        override fun toString(): String = "Card(${json.length} chars)"
    }

    /** One `outble` mirror / `blesend` record. */
    data class Mirror(val text: String) : ConsoleEvent {
        override fun toString(): String = "Mirror(${text.length} chars)"
    }

    /** The open chain was abandoned ("output not confirmed"); its bytes so far are dropped. */
    data object Abort : ConsoleEvent
}

/**
 * The P4 sent a malformed record: the caller answers stream RESET 1 (firmware-009 §6.2 #6).
 * [reason] is the firmware's fault name ([ConsoleRecords.FAULT_FLAGS] …), never content.
 * [delivered] holds the events this same [ConsoleReceiver.feed] call completed before the fault,
 * in order: they are as valid as any other and are handed on before the reset.
 */
class ConsoleMalformed(val reason: String, val delivered: List<ConsoleEvent> = emptyList()) : Exception(reason)

/**
 * Phone-side receiver of the P4's records (hw1rec `PhoneReceiver`): feed stream-2 bytes in order,
 * split however the DATA frames split them; [feed] returns the events completed by those bytes.
 * Implements firmware-009 §5.2 with errata 1–4:
 *  - the header rules first (flag bits 1–7, a phone → P4 type, MORE outside TEXT/BLOB, the length
 *    bounds), so a bad first record reports its own header fault (erratum 3);
 *  - then unknown types (0..1024 bytes, no MORE) and TICKET are skipped and counted, before INFO
 *    and inside an open chain alike (erratum 1);
 *  - then INFO first and once, a chain's type fixed, only ABORT besides it inside a chain, and the
 *    cap: a record with MORE that brings the chain to [ConsoleRecords.CHAIN_CAP] is malformed;
 *  - ABORT ends an open chain ([ConsoleEvent.Abort]); a stray one after INFO is ignored and counted,
 *    one before INFO is malformed (info-order, erratum 1).
 * A fault shows as soon as the offending header is complete and latches: every later [feed] throws
 * the same [ConsoleMalformed] until [reset]. One receiver per stream; not thread-safe. Buffers are
 * wiped once their record is handed on and on [reset].
 */
class ConsoleReceiver {
    private val header = ByteArray(ConsoleRecords.HEADER)
    private var headerHave = 0
    private var type = 0
    private var more = false
    private var recordLen = 0
    private var payloadHave = 0
    /** INFO, CARD and MIRROR payloads. */
    private val record = ByteArray(ConsoleRecords.PAYLOAD_MAX)
    /** The open TEXT/BLOB chain: each record's payload lands at [chainTotal]. */
    private val chain = ByteArray(ConsoleRecords.CHAIN_CAP)
    private var chainType = 0
    private var chainTotal = 0
    private var infoSeen = false
    private var failed: String? = null

    /** Records skipped (unknown types and TICKET) since the last [reset]. */
    var skipped: Int = 0
        private set

    /** Stray ABORT records ignored since the last [reset]. */
    var ignored: Int = 0
        private set

    /** The latched fault name, or null while the stream is sound. */
    val fault: String? get() = failed

    fun feed(bytes: ByteArray, off: Int = 0, len: Int = bytes.size - off): List<ConsoleEvent> {
        require(off >= 0 && len >= 0 && off <= bytes.size - len) { "range $off+$len outside ${bytes.size} bytes" }
        failed?.let { throw ConsoleMalformed(it) }
        val out = ArrayList<ConsoleEvent>(2)
        var i = off
        val end = off + len
        while (i < end) {
            if (headerHave < ConsoleRecords.HEADER) {
                header[headerHave++] = bytes[i++]
                if (headerHave == ConsoleRecords.HEADER) {
                    startRecord()?.let { reason -> fail(reason, out) }
                    if (recordLen == 0) finishRecord(out)
                }
                continue
            }
            val n = minOf(end - i, recordLen - payloadHave)
            when {
                ConsoleRecords.skippedAtPhone(type) -> Unit
                type == ConsoleRecords.TEXT || type == ConsoleRecords.BLOB ->
                    bytes.copyInto(chain, chainTotal + payloadHave, i, i + n)
                else -> bytes.copyInto(record, payloadHave, i, i + n)
            }
            payloadHave += n
            i += n
            if (payloadHave == recordLen) finishRecord(out)
        }
        return out
    }

    /** Back to a fresh stream (a new OPEN): state, counters and the latched fault cleared, buffers wiped. */
    fun reset() {
        header.fill(0)
        record.fill(0)
        chain.fill(0)
        headerHave = 0
        type = 0
        more = false
        recordLen = 0
        payloadHave = 0
        chainType = 0
        chainTotal = 0
        infoSeen = false
        failed = null
        skipped = 0
        ignored = 0
    }

    /** The header is complete: its fault (header rules, then the stream state), or null. */
    private fun startRecord(): String? {
        type = header[0].toInt() and 0xff
        val flags = header[1].toInt() and 0xff
        recordLen = (header[2].toInt() and 0xff) or ((header[3].toInt() and 0xff) shl 8)
        more = (flags and ConsoleRecords.MORE) != 0
        payloadHave = 0
        ConsoleRecords.headerFault(type, flags, recordLen)?.let { return it }
        if (ConsoleRecords.skippedAtPhone(type)) return null
        if (type == ConsoleRecords.INFO) return if (infoSeen) ConsoleRecords.FAULT_INFO_ORDER else null
        if (!infoSeen) return ConsoleRecords.FAULT_INFO_ORDER
        if (chainType == 0 || type == ConsoleRecords.ABORT) return null
        if (type != chainType) return ConsoleRecords.FAULT_INTERLEAVE
        val total = chainTotal + recordLen
        return if (total > ConsoleRecords.CHAIN_CAP || (more && total >= ConsoleRecords.CHAIN_CAP)) ConsoleRecords.FAULT_CAP else null
    }

    /** The whole record is in: apply it and hand on what it completes. */
    private fun finishRecord(out: MutableList<ConsoleEvent>) {
        when {
            ConsoleRecords.skippedAtPhone(type) -> skipped++
            type == ConsoleRecords.INFO -> {
                infoSeen = true
                out.add(ConsoleEvent.Info(takeRecordText()))
            }
            type == ConsoleRecords.CARD -> out.add(ConsoleEvent.Card(takeRecordText()))
            type == ConsoleRecords.MIRROR -> out.add(ConsoleEvent.Mirror(takeRecordText()))
            type == ConsoleRecords.ABORT -> {
                if (chainType == 0) {
                    ignored++
                } else {
                    endChain()
                    out.add(ConsoleEvent.Abort)
                }
            }
            else -> { // TEXT or BLOB: the header rules admit nothing else here
                chainTotal += recordLen
                if (more) {
                    chainType = type
                } else {
                    val event = if (type == ConsoleRecords.TEXT) {
                        ConsoleEvent.Text(String(chain, 0, chainTotal, Charsets.UTF_8))
                    } else {
                        ConsoleEvent.Blob(chain.copyOf(chainTotal))
                    }
                    endChain()
                    out.add(event)
                }
            }
        }
        headerHave = 0
        payloadHave = 0
    }

    private fun takeRecordText(): String =
        String(record, 0, recordLen, Charsets.UTF_8).also { record.fill(0, 0, recordLen) }

    private fun endChain() {
        chain.fill(0, 0, chainTotal)
        chainType = 0
        chainTotal = 0
    }

    private fun fail(reason: String, delivered: List<ConsoleEvent>): Nothing {
        failed = reason
        header.fill(0)
        record.fill(0)
        chain.fill(0)
        throw ConsoleMalformed(reason, delivered)
    }
}
