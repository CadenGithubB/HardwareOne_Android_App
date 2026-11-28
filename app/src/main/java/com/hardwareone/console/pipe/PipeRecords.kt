package com.hardwareone.console.pipe

/**
 * Console records: the byte layer inside the console stream (pipe slot 2). A mirror of the
 * firmware's `BLE_PhonePipeConsoleCore.h` (namespace hw1rec) for the phone role, checked against
 * the X4 fixture `phone_console_v2_records.json`. Pure: no I/O, no logging; nothing here ever
 * prints a payload (console traffic may hold a `login` line).
 *
 * Record = `type u8 | flags u8 (bit0 MORE, bits 1-7 zero) | len u16 LE | payload`.
 *  - P4 → phone: INFO 0x01 (the first record, once), TEXT 0x02 / BLOB 0x03 (one message per MORE
 *    chain, at most 4608 B), CARD 0x04, MIRROR 0x05, ABORT 0x06 (cuts the open chain); TICKET 0x07
 *    is reserved.
 *  - Phone → P4: COMMAND 0x81 (one CLI line, 1..511 B), BINARY 0x82 (one OTA frame, 13..489 B,
 *    starting `00 'HW1OTA' 01`); RESUME 0x83 is reserved.
 *  - A receiver skips (and counts) an unknown type and the reserved type addressed to it (0..1024
 *    B, no MORE). Malformed: flag bits 1-7, MORE outside TEXT/BLOB, a length out of bounds, a known
 *    type sent the wrong way, a BINARY without the OTA magic, and at the phone INFO not first or
 *    twice, another type inside an open chain, a chain past 4608 (or reaching it with MORE).
 *    The phone answers a malformed record with stream RESET 1.
 */
object PipeRecords {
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

    const val MORE = 0x01
    const val HEADER = 4
    const val PAYLOAD_MAX = 1024
    const val RECORD_MAX = HEADER + PAYLOAD_MAX
    const val INFO_MAX = 256
    const val TEXT_MAX = 1024
    const val CHAIN_MAX = 4608
    const val CARD_MAX = 512
    const val MIRROR_MAX = 512
    const val COMMAND_MAX = 511
    const val BINARY_MIN = 13
    const val BINARY_MAX = 489
    const val UNKNOWN_MAX = 1024

    /** Every BINARY payload starts with it (the OtaBleWire frame marker). */
    private val OTA_MAGIC = byteArrayOf(0, 'H'.code.toByte(), 'W'.code.toByte(), '1'.code.toByte(), 'O'.code.toByte(), 'T'.code.toByte(), 'A'.code.toByte(), 1)
    val otaMagic: ByteArray get() = OTA_MAGIC.copyOf()
    /** OTA head: magic + offset u32 BE; a chunk is 1..477 bytes. */
    const val OTA_HEAD = 12
    const val OTA_CHUNK_MAX = BINARY_MAX - OTA_HEAD

    /** The receiving side a rule is applied at. */
    enum class Side { P4, PHONE }

    enum class Verdict(val wire: String) { NEED_MORE("need-more"), DELIVER("deliver"), SKIP("skip"), IGNORE("ignore"), MALFORMED("malformed") }

    /** Why a record is malformed; [wire] is the fixture's and firmware's name. */
    enum class Fault(val wire: String) {
        NONE("none"), FLAGS("flags"), MORE("more"), LENGTH("length"), DIRECTION("direction"), MAGIC("magic"),
        TYPE("type"), INTERLEAVE("interleave"), CAP("cap"), STRAY_ABORT("stray-abort"), INFO_ORDER("info-order"),
    }

    class Header(val type: Int, val flags: Int, val len: Int) {
        val more: Boolean get() = flags and MORE != 0
        val size: Int get() = HEADER + len
    }

    /** One verdict on the record at the head of a stream (hw1rec::Scan). */
    class Scan(
        val verdict: Verdict,
        val fault: Fault = Fault.NONE,
        /** null until 4 bytes are there. */
        val header: Header? = null,
        /** The record's bytes (4 + len); 4 before the header. */
        val size: Int = HEADER,
        /** [PhoneReceiver]: this record ended a chain (its last record, or ABORT). */
        val chainEnd: Boolean = false,
    )

    private class TypeSpec(val dir: Int, val reserved: Boolean, val more: Boolean, val min: Int, val max: Int)

    /** dir 0 unknown, 1 P4 → phone, 2 phone → P4; reserved types carry the unknown bounds. */
    private fun spec(type: Int): TypeSpec = when (type) {
        INFO -> TypeSpec(1, false, false, 1, INFO_MAX)
        TEXT, BLOB -> TypeSpec(1, false, true, 1, TEXT_MAX)
        CARD -> TypeSpec(1, false, false, 1, CARD_MAX)
        MIRROR -> TypeSpec(1, false, false, 1, MIRROR_MAX)
        ABORT -> TypeSpec(1, false, false, 0, 0)
        TICKET -> TypeSpec(1, true, false, 0, UNKNOWN_MAX)
        COMMAND -> TypeSpec(2, false, false, 1, COMMAND_MAX)
        BINARY -> TypeSpec(2, false, false, BINARY_MIN, BINARY_MAX)
        RESUME -> TypeSpec(2, true, false, 0, UNKNOWN_MAX)
        else -> TypeSpec(0, false, false, 0, UNKNOWN_MAX)
    }

    private fun arriving(at: Side): Int = if (at == Side.P4) 2 else 1

    /** The fixture/firmware name of a type code: INFO .. RESUME, else UNKNOWN. */
    fun typeName(type: Int): String = when (type) {
        INFO -> "INFO"; TEXT -> "TEXT"; BLOB -> "BLOB"; CARD -> "CARD"; MIRROR -> "MIRROR"; ABORT -> "ABORT"
        TICKET -> "TICKET"; COMMAND -> "COMMAND"; BINARY -> "BINARY"; RESUME -> "RESUME"; else -> "UNKNOWN"
    }

    /** A record of this type is skipped (consumed and counted, not delivered) when it reaches [at]. */
    fun skipped(at: Side, type: Int): Boolean {
        val s = spec(type)
        return s.dir == 0 || (s.reserved && s.dir == arriving(at))
    }

    /** The stateless header rules at the receiving side, in the firmware's order. */
    fun headerFault(at: Side, h: Header): Fault {
        if (h.flags and MORE.inv() and 0xff != 0) return Fault.FLAGS
        val s = spec(h.type)
        if (s.dir != 0 && s.dir != arriving(at)) return Fault.DIRECTION
        if (h.more && !s.more) return Fault.MORE
        if (h.len < s.min || h.len > s.max) return Fault.LENGTH
        return Fault.NONE
    }

    /** `type | flags | len u16 LE`. */
    fun header(type: Int, flags: Int, len: Int): ByteArray {
        require(type in 0..0xff && flags in 0..0xff && len in 0..0xffff)
        return byteArrayOf(type.toByte(), flags.toByte(), len.toByte(), (len ushr 8).toByte())
    }

    /** Header plus payload, no bounds check (for builders and tests). */
    fun encode(type: Int, flags: Int, payload: ByteArray, off: Int = 0, len: Int = payload.size): ByteArray {
        val out = ByteArray(HEADER + len)
        header(type, flags, len).copyInto(out)
        System.arraycopy(payload, off, out, HEADER, len)
        return out
    }

    /**
     * One record at the start of [b] (offset [off], [have] bytes received so far), stateless.
     * Malformed shows as soon as the offending byte is there (header, or a BINARY's magic at the
     * P4); Deliver/Skip need the whole record. The verdict for a growing prefix never goes back.
     */
    fun scan(at: Side, b: ByteArray, off: Int, have: Int): Scan {
        if (have < HEADER) return Scan(Verdict.NEED_MORE)
        val h = Header(b[off].toInt() and 0xff, b[off + 1].toInt() and 0xff, (b[off + 2].toInt() and 0xff) or ((b[off + 3].toInt() and 0xff) shl 8))
        var fault = headerFault(at, h)
        if (fault == Fault.NONE && at == Side.P4 && h.type == BINARY) {
            val n = minOf(have - HEADER, OTA_MAGIC.size)
            for (i in 0 until n) if (b[off + HEADER + i] != OTA_MAGIC[i]) fault = Fault.MAGIC
        }
        val verdict = when {
            fault != Fault.NONE -> Verdict.MALFORMED
            have >= h.size -> if (skipped(at, h.type)) Verdict.SKIP else Verdict.DELIVER
            else -> Verdict.NEED_MORE
        }
        return Scan(verdict, fault, h, h.size)
    }

    /**
     * The phone's view of the P4's records (hw1rec::PhoneReceiver): [scan] at the phone plus INFO
     * first and once, the chain rules, and a stray ABORT ignored. State advances only on a whole
     * record (Deliver/Ignore); Skip leaves it; Malformed latches.
     */
    class PhoneReceiver {
        var infoSeen = false
            private set
        /** The open chain's type, 0 when none. */
        var chainType = 0
            private set
        var chainTotal = 0
            private set
        var fault = Fault.NONE
            private set
        val failed: Boolean get() = fault != Fault.NONE

        fun reset() {
            infoSeen = false; chainType = 0; chainTotal = 0; fault = Fault.NONE
        }

        fun next(b: ByteArray, off: Int, have: Int): Scan {
            val r = scan(Side.PHONE, b, off, have)
            if (failed) return Scan(Verdict.MALFORMED, fault, r.header, r.size)
            if (r.verdict == Verdict.MALFORMED) {
                fault = r.fault
                return r
            }
            val h = r.header ?: return r
            if (skipped(Side.PHONE, h.type)) return r
            val f = stateFault(h)
            if (f != Fault.NONE) {
                fault = f
                return Scan(Verdict.MALFORMED, f, h, r.size)
            }
            if (r.verdict == Verdict.NEED_MORE) return r
            return when (h.type) {
                INFO -> { infoSeen = true; r }
                ABORT -> if (chainType == 0) Scan(Verdict.IGNORE, Fault.NONE, h, r.size) else {
                    chainType = 0; chainTotal = 0
                    Scan(Verdict.DELIVER, Fault.NONE, h, r.size, chainEnd = true)
                }
                TEXT, BLOB -> {
                    chainTotal = (if (chainType != 0) chainTotal else 0) + h.len
                    if (h.more) {
                        chainType = h.type
                        r
                    } else {
                        chainType = 0; chainTotal = 0
                        Scan(Verdict.DELIVER, Fault.NONE, h, r.size, chainEnd = true)
                    }
                }
                else -> r
            }
        }

        private fun stateFault(h: Header): Fault {
            if (h.type == INFO) return if (infoSeen) Fault.INFO_ORDER else Fault.NONE
            if (!infoSeen) return Fault.INFO_ORDER
            if (chainType == 0 || h.type == ABORT) return Fault.NONE
            if (h.type != chainType) return Fault.INTERLEAVE
            val total = chainTotal + h.len
            return if (total > CHAIN_MAX || (h.more && total >= CHAIN_MAX)) Fault.CAP else Fault.NONE
        }
    }

    /** What the phone's receiver hands on (the X4 fixture's `deliveries`). */
    enum class Kind(val wire: String) { INFO("info"), TEXT("text"), BLOB("blob"), CARD("card"), MIRROR("mirror"), ABORT("abort") }

    /**
     * One delivery: one per INFO, CARD and MIRROR record, one per whole TEXT/BLOB chain, one per
     * ABORT (the cut chain's bytes so far; [chainType] says which type was cut).
     */
    class Delivery(val kind: Kind, val data: ByteArray, val chainType: Int = 0)

    /**
     * Turns the console stream's bytes (any DATA split) into [Delivery] items and at most one
     * malformed verdict. Bounded: a partial record waits in a [RECORD_MAX] buffer, an open chain in
     * a [CHAIN_MAX] one; both are zeroed as they are consumed and on [reset]. After a malformed
     * record everything is dropped until [reset] (a new stream).
     */
    class Assembler {
        private val receiver = PhoneReceiver()
        private val buffer = ByteArray(RECORD_MAX)
        private var buffered = 0
        private val chain = ByteArray(CHAIN_MAX)
        private var chainSize = 0
        private var chainType = 0
        /** Whole records consumed (delivered, skipped or ignored), and those skipped / ignored. */
        var records = 0
            private set
        var skipped = 0
            private set
        var ignored = 0
            private set
        /** Stream offset of the next record. */
        var offset = 0L
            private set
        /** The first malformed record's fault and offset, or null. */
        var malformed: Fault? = null
            private set
        var malformedAt = -1L
            private set

        fun reset() {
            receiver.reset()
            buffer.fill(0); buffered = 0
            chain.fill(0); chainSize = 0; chainType = 0
            records = 0; skipped = 0; ignored = 0; offset = 0
            malformed = null; malformedAt = -1
        }

        /** Feeds bytes; [out] gets every delivery they complete. false = malformed (now or before). */
        fun feed(b: ByteArray, off: Int, len: Int, out: (Delivery) -> Unit): Boolean {
            if (malformed != null) return false
            var at = off
            val end = off + len
            while (true) {
                // Top the buffer up to what the head record needs: its header first, then its size.
                val need = if (buffered < HEADER) HEADER else scan(Side.PHONE, buffer, 0, buffered).size.coerceAtMost(RECORD_MAX)
                if (buffered < need && at < end) {
                    val n = minOf(need - buffered, end - at)
                    System.arraycopy(b, at, buffer, buffered, n)
                    buffered += n
                    at += n
                }
                val r = receiver.next(buffer, 0, buffered)
                when (r.verdict) {
                    Verdict.NEED_MORE -> {
                        if (at >= end) return true
                        continue
                    }
                    Verdict.MALFORMED -> {
                        malformed = r.fault
                        malformedAt = offset
                        buffer.fill(0); buffered = 0
                        chain.fill(0); chainSize = 0
                        return false
                    }
                    else -> consume(r, out)
                }
            }
        }

        private fun consume(r: Scan, out: (Delivery) -> Unit) {
            val h = r.header!!
            val size = r.size
            records++
            offset += size
            when {
                r.verdict == Verdict.SKIP -> skipped++
                r.verdict == Verdict.IGNORE -> ignored++
                h.type == INFO || h.type == CARD || h.type == MIRROR -> {
                    val kind = when (h.type) { INFO -> Kind.INFO; CARD -> Kind.CARD; else -> Kind.MIRROR }
                    out(Delivery(kind, buffer.copyOfRange(HEADER, size)))
                }
                h.type == ABORT -> {
                    val cut = Delivery(Kind.ABORT, chain.copyOf(chainSize), chainType)
                    chain.fill(0, 0, chainSize); chainSize = 0; chainType = 0
                    out(cut)
                }
                else -> { // TEXT or BLOB: one delivery per whole chain
                    System.arraycopy(buffer, HEADER, chain, chainSize, h.len)
                    chainSize += h.len
                    chainType = h.type
                    if (r.chainEnd) {
                        val whole = Delivery(if (h.type == TEXT) Kind.TEXT else Kind.BLOB, chain.copyOf(chainSize))
                        chain.fill(0, 0, chainSize); chainSize = 0; chainType = 0
                        out(whole)
                    }
                }
            }
            buffer.fill(0, 0, size)
            buffered = 0
        }
    }

    /** Why a record builder refused (out of bounds, a newline, no OTA magic). No input text. */
    class Invalid(val reason: String) : IllegalArgumentException(reason)

    /**
     * One COMMAND record: one CLI line of 1..511 UTF-8 bytes without LF. Other bytes go through
     * unchanged (the P4 drops NUL and maps CR and TAB to space itself).
     */
    fun command(line: ByteArray): ByteArray {
        if (line.size !in 1..COMMAND_MAX) throw Invalid("A command is 1 to $COMMAND_MAX bytes.")
        if (line.any { it == '\n'.code.toByte() }) throw Invalid("A command is one line.")
        return encode(COMMAND, 0, line)
    }

    fun command(line: String): ByteArray = command(line.toByteArray(Charsets.UTF_8))

    /** One BINARY record carrying one OTA frame: 13..489 bytes starting with `00 'HW1OTA' 01`. */
    fun binary(frame: ByteArray): ByteArray {
        if (frame.size !in BINARY_MIN..BINARY_MAX) throw Invalid("A binary frame is $BINARY_MIN to $BINARY_MAX bytes.")
        for (i in OTA_MAGIC.indices) if (frame[i] != OTA_MAGIC[i]) throw Invalid("A binary frame starts with the OTA marker.")
        return encode(BINARY, 0, frame)
    }

    /** One OTA frame: `00 'HW1OTA' 01 | offset u32 BE | chunk` (chunk 1..477 bytes). */
    fun otaFrame(offset: Long, chunk: ByteArray): ByteArray {
        if (offset !in 0..0xFFFF_FFFFL) throw Invalid("OTA offset out of range.")
        if (chunk.size !in 1..OTA_CHUNK_MAX) throw Invalid("An OTA chunk is 1 to $OTA_CHUNK_MAX bytes.")
        val out = ByteArray(OTA_HEAD + chunk.size)
        OTA_MAGIC.copyInto(out)
        for (i in 0 until 4) out[8 + i] = (offset ushr (24 - 8 * i)).toByte()
        chunk.copyInto(out, OTA_HEAD)
        return out
    }
}
