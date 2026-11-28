package com.hardwareone.console.pipe

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.PKCS5S2ParametersGenerator
import org.bouncycastle.crypto.params.KeyParameter
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/**
 * The phone link secret (HW1-PIPE-v1, decision Q6 / A-7 / A-9): entry rules and the PSK
 * derivation. The secret is either
 *  - a **pairing code** made by HardwareOne's `phone pair new` (16 symbols, [PipePairCode]): relay
 *    and the app console. Any spelling the device accepts is canonicalised to the 16 uppercase
 *    symbols, exactly as the device stores it, before PBKDF2. A code typed on the device with
 *    `phone secret <code>` is canonicalised the same way but gives the relay only; or
 *  - a **passphrase** set with `phone secret <passphrase>` on the device: relay only.
 *
 * Both sides must derive from the same bytes, so [normalize] accepts only what the device's
 * `phone secret` command (BLE_Server.cpp `phoneSecretCommand`, `blePassphrasePolicyError`) stores,
 * and refuses rather than reinterprets anything it would read differently. Nothing here logs or
 * echoes the secret; refusal reasons never contain input text.
 */
object PipeSecret {
    const val MIN_BYTES = 10
    const val MAX_BYTES = 128
    const val ITERATIONS = 100_000
    const val SALT = "HW1-PIPE-v1"

    /** Which kind of secret is stored (shown to the user; the value never is). */
    enum class Kind { CODE, PASSPHRASE }

    sealed class Result {
        /**
         * The exact bytes to store and derive from: the canonical code, or the trimmed UTF-8
         * passphrase. The caller owns and wipes them.
         */
        class Ok(val bytes: ByteArray, val kind: Kind) : Result()

        /** Why the entry was refused: a short user-facing sentence without the input. */
        class Invalid(val reason: String) : Result()
    }

    /**
     * Applies the firmware command's checks in its order: no NUL/CR/LF (the serial console cannot
     * enter them), strict UTF-8, trim of outer ASCII whitespace bytes (Arduino `String::trim`),
     * empty, at most [MAX_BYTES]; then a valid pairing code in any accepted spelling becomes its
     * canonical form ([Kind.CODE]); anything else must pass the strength policy (at least
     * [MIN_BYTES]; ASCII upper, lower, digit, punctuation) and is kept as typed. Lengths are UTF-8
     * bytes, as the firmware counts them. "clear" is the firmware's own keyword, but no spelling of
     * it can pass the length rule.
     */
    fun normalize(input: CharSequence): Result {
        // A pasted code may carry a trailing newline: the code's own outer trim covers CR/LF too.
        codeEntry(input)?.let { return Result.Ok(it, Kind.CODE) }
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
            val trimmedBytes = encoded.copyOfRange(start, end)
            try {
                policyError(encoded, start, end)?.let { return Result.Invalid(codeHint(trimmedBytes) ?: it) }
                return Result.Ok(trimmedBytes.copyOf(), Kind.PASSPHRASE)
            } finally {
                trimmedBytes.fill(0)
            }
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
     * The canonical code when [input] is a pairing code in any spelling the device accepts (ASCII,
     * at most [MAX_BYTES] after the outer trim, as `phone secret` checks before parsing), else null.
     */
    private fun codeEntry(input: CharSequence): ByteArray? {
        if (input.length > 4 * MAX_BYTES || input.any { it.code >= 0x80 }) return null
        val bytes = ByteArray(input.length) { input[it].code.toByte() }
        try {
            var start = 0
            var end = bytes.size
            while (start < end && trimmed(bytes[start])) start++
            while (end > start && trimmed(bytes[end - 1])) end--
            if (end - start > MAX_BYTES) return null
            return PipePairCode.canonical(bytes)
        } finally {
            bytes.fill(0)
        }
    }

    /** Which kind [stored] (normalised bytes as saved) is: a canonical code or a passphrase. */
    fun kindOf(stored: ByteArray): Kind = if (PipePairCode.isCanonical(stored)) Kind.CODE else Kind.PASSPHRASE

    /**
     * A refused entry of 16 code symbols whose check symbol does not match is a mistyped pairing
     * code: say so instead of quoting the passphrase rules. Never contains the input.
     */
    private fun codeHint(trimmed: ByteArray): String? =
        if (PipePairCode.diagnose(trimmed) == PipePairCode.Fault.CHECK) {
            "That pairing code has a typo (its check symbol does not match). Compare it with the code HardwareOne showed."
        } else {
            null
        }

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
