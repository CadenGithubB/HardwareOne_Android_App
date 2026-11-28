package com.hardwareone.console.pipe

/**
 * The device-made pairing code (`phone pair new` on HardwareOne): an exact port of the firmware's
 * `BLE_PhonePairCode.h` (namespace hw1code), checked against the 535 code vectors of the X4
 * fixture `phone_console_v2_records.json`.
 *
 * 16 symbols of `0123456789ABCDEFGHJKMNPQRSTVWXYZ` (value = index): 15 data symbols and one check
 * symbol over GF(2^5), modulus x^5 + x^2 + 1 (0x25), alpha = x:
 * `check = sum_{i=0..14} alpha^(i+1) * v_i` (addition = XOR). Every single wrong symbol and every
 * swap of two different symbols changes the sum, so both are always rejected.
 *
 * The canonical form (the 16 uppercase symbols) is what the device stores and what PBKDF2 consumes,
 * byte for byte; the display form is `XXXX-XXXX-XXXX-XXXX`. Entry is forgiving: outer ASCII
 * whitespace trimmed, case folded, `-` and space dropped anywhere, I and L read as 1, O as 0; any
 * other byte (U included) means "not a code", and the text is an ordinary passphrase instead.
 *
 * Nothing here logs; buffers that held a code are zeroed. The phone never generates codes.
 */
object PipePairCode {
    const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    const val SYMBOLS = 16
    const val DATA_SYMBOLS = 15
    const val DISPLAY_LENGTH = 19
    private const val MODULUS = 0x25

    /** Why a text is not a code (the X4 fixture's `reason`). */
    enum class Fault(val wire: String) {
        /** A byte that is neither a symbol, an alias nor a separator. */
        SYMBOL("symbol"),
        /** Not exactly 16 symbols. */
        LENGTH("length"),
        /** 16 symbols whose check symbol does not match. */
        CHECK("check"),
    }

    /** x * a in GF(2^5) (low 5 bits used). */
    internal fun gfMulX(a: Int): Int {
        val s = (a and 31) shl 1
        return if (s and 0x20 != 0) s xor MODULUS else s
    }

    /** a * b in GF(2^5) (low 5 bits of each used). */
    internal fun gfMul(a: Int, b: Int): Int {
        var r = 0
        var x = a and 31
        var y = b and 31
        while (y != 0) {
            if (y and 1 != 0) r = r xor x
            x = gfMulX(x)
            y = y ushr 1
        }
        return r
    }

    /** The check symbol's value (0..31) for 15 data values (low 5 bits used). */
    fun checkValue(values: IntArray): Int {
        require(values.size >= DATA_SYMBOLS)
        var weight = 1
        var check = 0
        for (i in 0 until DATA_SYMBOLS) {
            weight = gfMulX(weight)
            check = check xor gfMul(weight, values[i])
        }
        return check
    }

    /** One entry byte's value after case folding and the I/L/O aliases, or -1 (separators included). */
    internal fun valueOf(byte: Int): Int {
        var c = byte and 0xff
        if (c in 'a'.code..'z'.code) c -= 'a'.code - 'A'.code
        if (c == 'I'.code || c == 'L'.code) return 1
        if (c == 'O'.code) return 0
        return ALPHABET.indexOf(c.toChar()).takeIf { c < 0x80 } ?: -1
    }

    private fun outerSpace(b: Byte): Boolean = b.toInt() == 0x20 || b.toInt() in 0x09..0x0d

    /**
     * Why [text] (the bytes as typed, UTF-8) is not a code, or null when it is one; [values]
     * receives the 16 symbol values when it is. The order is the X4 generator's: any non-symbol
     * byte is SYMBOL, then a count other than 16 LENGTH, then a wrong check CHECK. It accepts
     * exactly what `hw1code::parse` accepts.
     */
    private fun scan(text: ByteArray, values: IntArray): Fault? {
        var start = 0
        var end = text.size
        while (start < end && outerSpace(text[start])) start++
        while (end > start && outerSpace(text[end - 1])) end--
        var n = 0
        var tooMany = false
        for (i in start until end) {
            val c = text[i].toInt() and 0xff
            if (c == '-'.code || c == ' '.code) continue
            val v = valueOf(c)
            if (v < 0) return Fault.SYMBOL
            if (n < SYMBOLS) values[n] = v else tooMany = true
            n++
        }
        if (tooMany || n != SYMBOLS) return Fault.LENGTH
        if (checkValue(values) != values[DATA_SYMBOLS]) return Fault.CHECK
        return null
    }

    /** Why [text] is not a valid code, or null when it is one. */
    fun diagnose(text: ByteArray): Fault? {
        val v = IntArray(SYMBOLS)
        return try { scan(text, v) } finally { v.fill(0) }
    }

    /**
     * The canonical code (16 uppercase ASCII bytes) when [text] is a valid code in any accepted
     * spelling, else null. The caller owns and wipes the result.
     */
    fun canonical(text: ByteArray): ByteArray? {
        val v = IntArray(SYMBOLS)
        try {
            if (scan(text, v) != null) return null
            return ByteArray(SYMBOLS) { ALPHABET[v[it]].code.toByte() }
        } finally {
            v.fill(0)
        }
    }

    fun isCode(text: ByteArray): Boolean = diagnose(text) == null

    /** [bytes] already are a canonical code: 16 alphabet symbols with a valid check. */
    fun isCanonical(bytes: ByteArray): Boolean {
        if (bytes.size != SYMBOLS) return false
        val v = IntArray(SYMBOLS)
        try {
            for (i in 0 until SYMBOLS) {
                val idx = ALPHABET.indexOf((bytes[i].toInt() and 0xff).toChar())
                if (idx < 0 || bytes[i].toInt() and 0x80 != 0) return false
                v[i] = idx
            }
            return checkValue(v) == v[DATA_SYMBOLS]
        } finally {
            v.fill(0)
        }
    }

    /** The canonical code for 15 data values (low 5 bits used) plus their check (tests only). */
    fun fromValues(values: IntArray): String {
        val data = IntArray(DATA_SYMBOLS) { values[it] and 31 }
        return buildString {
            for (x in data) append(ALPHABET[x])
            append(ALPHABET[checkValue(data)])
        }
    }

    /** `XXXX-XXXX-XXXX-XXXX` from the 16 canonical symbols. */
    fun display(canonical: ByteArray): String {
        require(canonical.size == SYMBOLS && canonical.all { ALPHABET.indexOf(it.toInt().toChar()) >= 0 && it >= 0 }) {
            "display() needs the 16 canonical symbols"
        }
        return buildString(DISPLAY_LENGTH) {
            for (i in 0 until SYMBOLS) {
                if (i > 0 && i % 4 == 0) append('-')
                append(canonical[i].toInt().toChar())
            }
        }
    }
}
