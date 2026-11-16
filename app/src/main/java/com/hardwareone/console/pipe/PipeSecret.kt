package com.hardwareone.console.pipe

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.PKCS5S2ParametersGenerator
import org.bouncycastle.crypto.params.KeyParameter
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/**
 * The dedicated pipe passphrase (HW1-PIPE-v1, decision Q6 / A-7 / A-9): entry rules and the PSK
 * derivation. Both sides must derive from the same bytes, so [normalize] accepts only what the P4's
 * serial command `phone secret` would store unchanged (Bluetooth.cpp `phoneSecretCommand`,
 * `blePassphrasePolicyError`), and refuses rather than reinterprets anything it would read
 * differently. Nothing here logs or echoes the secret; refusal reasons never contain input text.
 *
 * Phone link v2 adds the pairing code (firmware-009 §5.5, `BLE_PhonePairCode.h`): 16 symbols of
 * [CODE_ALPHABET] whose last is a GF(2⁵) check over the other 15. The P4's `phone pair new` makes
 * one; entered here (any spelling [parseCode] accepts) it is stored and derived as its 16 canonical
 * symbols, ahead of the passphrase rules, exactly as the P4 stores it. Every other text keeps the
 * passphrase rules byte for byte.
 */
object PipeSecret {
    const val MIN_BYTES = 10
    const val MAX_BYTES = 128
    const val ITERATIONS = 100_000
    const val SALT = "HW1-PIPE-v1"

    /** The pairing code's symbols; a symbol's value is its index (no I, L, O or U). */
    const val CODE_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    const val CODE_SYMBOLS = 16

    sealed class Result {
        /**
         * The exact bytes to store and derive from: a pairing code's 16 canonical ASCII symbols, or
         * the passphrase's trimmed UTF-8. The caller owns and wipes them.
         */
        class Ok(val bytes: ByteArray) : Result()

        /** Why the entry was refused: a short user-facing sentence without the input. */
        class Invalid(val reason: String) : Result()
    }

    /**
     * A valid pairing code ([parseCode]) comes first and gives its 16 canonical symbols: no class
     * rule applies to it, and since only the canonical form is stored and derived from, any spelling
     * the code accepts (outer line breaks included) gives the P4's bytes. Every other text gets the
     * firmware command's checks in its order: no NUL/CR/LF (the serial console cannot enter them),
     * strict UTF-8, trim of outer ASCII whitespace bytes (Arduino `String::trim`), empty, at most
     * [MAX_BYTES], then the strength policy (at least [MIN_BYTES]; ASCII upper, lower, digit,
     * punctuation). Lengths are UTF-8 bytes, as the firmware counts them. "clear" is the firmware's
     * own keyword, but no spelling of it can pass the length rule.
     */
    fun normalize(input: CharSequence): Result {
        parseCode(input)?.let { return Result.Ok(it.toByteArray(Charsets.US_ASCII)) }
        for (i in 0 until input.length) {
            val c = input[i]
            if (c == '\u0000' || c == '\r' || c == '\n') {
                return Result.Invalid("The passphrase cannot contain line breaks or NUL characters (the device's console cannot enter them).")
            }
        }
        // Sized for the worst case (3 bytes per UTF-16 unit) so the encoder never reallocates and
        // leaves an unwiped copy behind.
        val out = ByteBuffer.allocate(input.length * 3)
        try {
            val encoder = Charsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            // Anything but UNDERFLOW (complete) is a refusal: an unpaired surrogate is malformed input.
            if (!encoder.encode(CharBuffer.wrap(input), out, true).isUnderflow || !encoder.flush(out).isUnderflow) {
                return Result.Invalid("The passphrase contains an invalid character (a broken emoji or symbol). Retype it.")
            }
            val encoded = out.array()
            var start = 0
            var end = out.position()
            while (start < end && trimmed(encoded[start])) start++
            while (end > start && trimmed(encoded[end - 1])) end--
            val length = end - start
            if (length == 0) return Result.Invalid("Enter a passphrase.")
            if (length > MAX_BYTES) {
                return Result.Invalid("The passphrase must be at most $MAX_BYTES bytes (accented letters and emoji take 2 to 4 bytes each).")
            }
            policyError(encoded, start, end)?.let { return Result.Invalid(it) }
            return Result.Ok(encoded.copyOfRange(start, end))
        } finally {
            out.array().fill(0)
        }
    }

    /**
     * PBKDF2-HMAC-SHA256(secret, ASCII "HW1-PIPE-v1" (11 bytes, no NUL), 100000 iterations) -> 32 bytes.
     * [secret] is used exactly as given (pass [Result.Ok.bytes]). Slow by design: call it off the
     * main thread and Bluetooth callbacks, before advertising (R5).
     */
    fun derivePsk(secret: ByteArray): ByteArray {
        val generator = PKCS5S2ParametersGenerator(SHA256Digest())
        generator.init(secret, SALT.toByteArray(Charsets.US_ASCII), ITERATIONS)
        return (generator.generateDerivedMacParameters(256) as KeyParameter).key
    }

    /**
     * The canonical 16 symbols when [text] is a pairing code, else null. Entry is normalised as on
     * the P4 (firmware-009 §5.5): outer ASCII whitespace (09–0D, 20) trimmed, ASCII letters
     * upper-cased, `-` and space dropped anywhere, I and L read as 1 and O as 0; any other character
     * (U, other whitespace and everything outside ASCII included) means "not a code". Then exactly
     * [CODE_SYMBOLS] symbols must remain and the last must equal the check of the other 15.
     */
    fun parseCode(text: CharSequence): String? {
        val values = IntArray(CODE_SYMBOLS)
        try {
            if (codeFault(text, values) != null) return null
            val canonical = CharArray(CODE_SYMBOLS) { CODE_ALPHABET[values[it]] }
            return String(canonical).also { canonical.fill('\u0000') }
        } finally {
            values.fill(0)
        }
    }

    fun isCode(text: CharSequence): Boolean = parseCode(text) != null

    /** `XXXX-XXXX-XXXX-XXXX` from the 16 canonical symbols ([parseCode]'s result). */
    fun displayCode(canonical: String): String {
        require(canonical.length == CODE_SYMBOLS) { "a canonical code has $CODE_SYMBOLS symbols" }
        return canonical.chunked(4).joinToString("-")
    }

    /**
     * True when [secret] (stored or [normalize]d bytes) is exactly a valid code's 16 canonical
     * symbols, the only form the phone stores a code in: what decides whether the phone may want
     * the console (firmware-009 §6.2 #7). A passphrase never qualifies: the class rules it passed
     * need a lowercase letter, which no canonical code has.
     */
    fun isCanonicalCode(secret: ByteArray): Boolean {
        if (secret.size != CODE_SYMBOLS) return false
        val values = IntArray(CODE_SYMBOLS)
        try {
            for (i in 0 until CODE_SYMBOLS) {
                val b = secret[i].toInt() and 0xff
                values[i] = if (b < 0x80) CODE_ALPHABET.indexOf(b.toChar()) else -1
                if (values[i] < 0) return false
            }
            return codeCheck(values) == values[CODE_SYMBOLS - 1]
        } finally {
            values.fill(0)
        }
    }

    /** Why [text] is not a pairing code (the order of X4's `reason`). */
    internal enum class CodeFault { SYMBOL, LENGTH, CHECK }

    /**
     * Null when [text] is a code, with its symbol values in [values] (at least [CODE_SYMBOLS]
     * long); otherwise the first rule it breaks: a character that is no symbol anywhere, then the
     * symbol count, then the check. The caller wipes [values].
     */
    internal fun codeFault(text: CharSequence, values: IntArray = IntArray(CODE_SYMBOLS)): CodeFault? {
        var start = 0
        var end = text.length
        while (start < end && codeTrimmed(text[start])) start++
        while (end > start && codeTrimmed(text[end - 1])) end--
        var n = 0
        for (i in start until end) {
            val c = text[i]
            if (c == '-' || c == ' ') continue
            val value = codeValue(c)
            if (value < 0) return CodeFault.SYMBOL
            if (n < CODE_SYMBOLS) values[n] = value
            n++
        }
        if (n != CODE_SYMBOLS) return CodeFault.LENGTH
        return if (codeCheck(values) == values[CODE_SYMBOLS - 1]) null else CodeFault.CHECK
    }

    /** One entry character's symbol value after case folding and the I/L/O aliases, or -1. */
    private fun codeValue(c: Char): Int {
        val upper = if (c in 'a'..'z') c - ('a' - 'A') else c
        return when (upper) {
            'I', 'L' -> 1
            'O' -> 0
            else -> CODE_ALPHABET.indexOf(upper)
        }
    }

    /** `check = Σ_{i=0..14} α^(i+1)·v_i` over GF(2⁵), modulus x⁵+x²+1 (0x25), α = x, add = XOR. */
    private fun codeCheck(values: IntArray): Int {
        var weight = 1
        var check = 0
        for (i in 0 until CODE_SYMBOLS - 1) {
            weight = gfMulX(weight)
            check = check xor gfMul(weight, values[i])
        }
        return check
    }

    private fun gfMulX(a: Int): Int {
        val shifted = (a and 31) shl 1
        return if ((shifted and 0x20) != 0) shifted xor CODE_MODULUS else shifted
    }

    private fun gfMul(a: Int, b: Int): Int {
        var x = a and 31
        var y = b and 31
        var r = 0
        while (y != 0) {
            if ((y and 1) != 0) r = r xor x
            x = gfMulX(x)
            y = y ushr 1
        }
        return r
    }

    /** The code's outer trim: C-locale `isspace` (09–0D, 20), as [trimmed] for bytes. */
    private fun codeTrimmed(c: Char): Boolean = c == ' ' || c in '\u0009'..'\u000d'

    private const val CODE_MODULUS = 0x25

    /** `blePassphrasePolicyError`: length first, then each class in the firmware's order. */
    private fun policyError(b: ByteArray, start: Int, end: Int): String? {
        if (end - start < MIN_BYTES) return "The passphrase must be at least $MIN_BYTES bytes."
        var upper = false
        var lower = false
        var digit = false
        var symbol = false
        // C-locale ctype: bytes 0x80 and above count toward the length but belong to no class.
        for (i in start until end) {
            when (b[i].toInt() and 0xff) {
                in 0x41..0x5a -> upper = true
                in 0x61..0x7a -> lower = true
                in 0x30..0x39 -> digit = true
                in 0x21..0x2f, in 0x3a..0x40, in 0x5b..0x60, in 0x7b..0x7e -> symbol = true
            }
        }
        return when {
            !upper -> "The passphrase must include an uppercase letter (A–Z)."
            !lower -> "The passphrase must include a lowercase letter (a–z)."
            !digit -> "The passphrase must include a digit (0–9)."
            !symbol -> "The passphrase must include an ASCII symbol such as ! # - or @."
            else -> null
        }
    }

    /** `isspace` in the C locale: tab, LF, VT, FF, CR and space. */
    private fun trimmed(b: Byte): Boolean = b.toInt() == 0x20 || b.toInt() in 0x09..0x0d
}
